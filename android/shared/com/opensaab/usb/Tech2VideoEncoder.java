// SPDX-License-Identifier: MPL-2.0
package com.opensaab.usb;

import android.graphics.Bitmap;
import android.graphics.ImageFormat;
import android.media.Image;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.media.MediaFormat;
import android.media.MediaMuxer;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.concurrent.TimeUnit;

/** Silent AVC track. One worker owns the codec, muxer and reusable conversion buffers. */
final class Tech2VideoEncoder {
    static final int WIDTH = 480, HEIGHT = 848;
    private static final int FPS = 8, AREA = WIDTH * HEIGHT;
    private static final long FRAME_US = 1_000_000L / FPS;
    private final int[] pixels = new int[AREA];
    private final byte[] yuv = new byte[AREA * 3 / 2];
    private final MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
    private MediaCodec codec;
    private MediaMuxer muxer;
    private int track = -1;
    private boolean muxing, eos, finishing;
    private long lastInputUs = -1, lastOutputUs = -1;

    Tech2VideoEncoder(File newEmptyPartial) throws IOException {
        if (!newEmptyPartial.isFile() || newEmptyPartial.length() != 0)
            throw new IOException("Expected an empty video staging file");
        try {
            MediaFormat format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, WIDTH, HEIGHT);
            format.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible);
            format.setInteger(MediaFormat.KEY_BIT_RATE, 1_500_000);
            format.setInteger(MediaFormat.KEY_FRAME_RATE, FPS);
            format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);
            format.setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT601_NTSC);
            format.setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED);
            format.setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO);
            String name = new MediaCodecList(MediaCodecList.REGULAR_CODECS).findEncoderForFormat(format);
            if (name == null) throw new IOException("No compatible AVC encoder");
            codec = MediaCodec.createByCodecName(name);
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            codec.start();
            muxer = new MediaMuxer(newEmptyPartial.getAbsolutePath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
        } catch (IOException | RuntimeException e) {
            release();
            throw new IOException("Cannot initialize video encoding", e);
        }
    }

    void frame(Bitmap argb, long presentationTimeUs) throws IOException {
        if (codec == null || finishing || eos || argb == null || argb.getWidth() != WIDTH || argb.getHeight() != HEIGHT
                || (lastInputUs < 0 ? presentationTimeUs != 0 : presentationTimeUs <= lastInputUs))
            throw new IOException("Invalid video frame or time");
        try {
            argb.getPixels(pixels, 0, WIDTH, 0, 0, WIDTH, HEIGHT);
            convert();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
            int index = input(deadline);
            // The codec owns this image and invalidates its planes on queueInputBuffer.
            Image image = codec.getInputImage(index);
            if (image == null || image.getFormat() != ImageFormat.YUV_420_888
                    || image.getWidth() != WIDTH || image.getHeight() != HEIGHT)
                throw new IOException("Unsupported video input image");
            Image.Plane[] planes = image.getPlanes();
            if (planes.length != 3) throw new IOException("Invalid video plane count");
            copy(planes[0], 0, WIDTH, HEIGHT);
            copy(planes[1], AREA, WIDTH / 2, HEIGHT / 2);
            copy(planes[2], AREA + AREA / 4, WIDTH / 2, HEIGHT / 2);
            codec.queueInputBuffer(index, 0, yuv.length, presentationTimeUs, 0);
            lastInputUs = presentationTimeUs;
            while (drain(0)) checkDeadline(deadline);
            if (eos) throw new IOException("Premature video end");
        } catch (RuntimeException e) {
            throw new IOException("Cannot encode video frame", e);
        }
    }

    void finish() throws IOException {
        if (codec == null || finishing || lastInputUs < 0) throw new IOException("No active video");
        finishing = true;
        try {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            codec.queueInputBuffer(input(deadline), 0, 0, lastInputUs + FRAME_US, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
            while (!eos) {
                checkDeadline(deadline);
                drain(10_000);
            }
            if (!muxing || lastOutputUs < 0) throw new IOException("No encoded video samples");
            // Give even a single-frame clip a duration. A pause before the final frame
            // must not stretch that frame by the length of the pause.
            info.set(0, 0, lastOutputUs + FRAME_US, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
            muxer.writeSampleData(track, ByteBuffer.allocateDirect(1), info);
            muxer.stop();
            muxing = false;
            muxer.release();
            muxer = null;
        } catch (RuntimeException e) {
            throw new IOException("Cannot finalize video", e);
        }
    }

    private static void checkDeadline(long deadline) throws IOException {
        if (System.nanoTime() - deadline >= 0) throw new IOException("Video encoder timeout");
    }

    private int input(long deadline) throws IOException {
        for (;;) {
            checkDeadline(deadline);
            int index = codec.dequeueInputBuffer(10_000);
            if (index >= 0) return index;
            // An encoder may withhold input until the client returns its output.
            while (drain(0)) checkDeadline(deadline);
            if (eos) throw new IOException("Premature video end");
        }
    }

    private boolean drain(long waitUs) throws IOException {
        int index = codec.dequeueOutputBuffer(info, waitUs);
        if (index == MediaCodec.INFO_TRY_AGAIN_LATER) return false;
        if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
            if (muxing) throw new IOException("Video format changed during recording");
            track = muxer.addTrack(codec.getOutputFormat());
            muxer.start();
            muxing = true;
        } else if (index >= 0) {
            try {
                eos = (info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                // The output format already carries AVC codec-specific data.
                if (info.size > 0 && (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                    ByteBuffer sample = codec.getOutputBuffer(index);
                    if (!muxing || sample == null || info.presentationTimeUs <= lastOutputUs)
                        throw new IOException("Invalid video sample");
                    info.flags &= ~MediaCodec.BUFFER_FLAG_END_OF_STREAM;
                    muxer.writeSampleData(track, sample, info);
                    lastOutputUs = info.presentationTimeUs;
                }
            } finally {
                codec.releaseOutputBuffer(index, false);
            }
        }
        return !eos;
    }

    // Limited-range BT.601. Average each 2x2 cell for chroma, preserving full-resolution luma.
    private void convert() {
        int uv = AREA;
        for (int row = 0; row < HEIGHT; row += 2) {
            for (int x = 0; x < WIDTH; x += 2) {
                int red = 0, green = 0, blue = 0;
                for (int dy = 0; dy < 2; dy++) {
                    int p = (row + dy) * WIDTH + x;
                    for (int dx = 0; dx < 2; dx++, p++) {
                        int rgb = pixels[p];
                        int r = (rgb >> 16) & 255, g = (rgb >> 8) & 255, b = rgb & 255;
                        yuv[p] = (byte)(16 + ((66 * r + 129 * g + 25 * b + 128) >> 8));
                        red += r;
                        green += g;
                        blue += b;
                    }
                }
                yuv[uv] = (byte)(128 + ((-38 * red - 74 * green + 112 * blue + 512) >> 10));
                yuv[uv + AREA / 4] = (byte)(128 + ((112 * red - 94 * green - 18 * blue + 512) >> 10));
                uv++;
            }
        }
    }

    // U and V may be two interleaved views of one buffer. Leave every other byte intact.
    private void copy(Image.Plane plane, int src, int width, int height) throws IOException {
        ByteBuffer dest = plane.getBuffer();
        int base = dest.position(), row = plane.getRowStride(), step = plane.getPixelStride();
        long span = (width - 1L) * step + 1;
        if (step < 1 || row < span || (height - 1L) * row + span > dest.remaining())
            throw new IOException("Invalid video plane layout");
        if (step == 1 && row == width) {
            dest.put(yuv, src, width * height);
            return;
        }
        for (int y = 0; y < height; y++, src += width) {
            int dst = base + row * y;
            if (step == 1) {
                dest.position(dst);
                dest.put(yuv, src, width);
            } else {
                for (int x = 0; x < width; x++) dest.put(dst + x * step, yuv[src + x]);
            }
        }
    }

    void release() {
        if (codec != null) {
            try { codec.release(); } catch (RuntimeException ignored) {}
            codec = null;
        }
        if (muxer != null) {
            if (muxing) {
                try { muxer.stop(); } catch (RuntimeException ignored) {}
            }
            try { muxer.release(); } catch (RuntimeException ignored) {}
            muxer = null;
            muxing = false;
        }
        Arrays.fill(pixels, 0);
        Arrays.fill(yuv, (byte)0);
    }
}
