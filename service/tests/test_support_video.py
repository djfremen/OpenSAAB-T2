# SPDX-License-Identifier: MPL-2.0
import datetime
import hashlib
import io
import unittest
from fastapi import FastAPI
from fastapi.testclient import TestClient
from service.support_reports_api import VIDEO_MAX_BYTES, make_router


def fake_mp4(brand=b'mp42', payload=b'\x00' * 128):
    return b'\x00\x00\x00\x18ftyp' + brand + b'\x00\x00\x00\x00isommp42' + payload


class VideoStore:
    def __init__(self):
        self.objects = {}
        self.modified = {}
        self.fail = False
        self.fail_video_put = False

    def put_object(self, **kw):
        if self.fail or (self.fail_video_put and kw['Key'].startswith('support-videos/')):
            raise RuntimeError('private storage detail')
        if kw.get('IfNoneMatch') == '*' and kw['Key'] in self.objects:
            raise FileExistsError('PreconditionFailed')
        body = kw['Body']
        data = body.read() if hasattr(body, 'read') else bytes(body)
        self.objects[kw['Key']] = (data, kw.get('Metadata', {}))
        self.modified[kw['Key']] = datetime.datetime.now(datetime.timezone.utc)

    def delete_object(self, **kw):
        self.objects.pop(kw['Key'], None)
        self.modified.pop(kw['Key'], None)

    def head_object(self, **kw):
        if self.fail:
            raise RuntimeError('private storage detail')
        body, meta = self.objects[kw['Key']]
        return {
            'ContentLength': len(body),
            'Metadata': meta,
            'LastModified': self.modified[kw['Key']],
        }

    def get_object(self, **kw):
        if self.fail:
            raise RuntimeError('private storage detail')
        return {'Body': io.BytesIO(self.objects[kw['Key']][0])}


class SupportVideoUploadTests(unittest.TestCase):
    def setUp(self):
        self.store = VideoStore()
        self.app = FastAPI()
        self.app.include_router(make_router(lambda: self.store, lambda: 'private-test-bucket', lambda: 'test-only-admin'))
        self.client = TestClient(self.app)
        self.report = {
            'format': 1,
            'app': 'com.opensaab.tech2',
            'android_api': 30,
            'description': 'Synthetic report for video attachment',
            'recent_sessions': [{'adapter': 'offline', 'logs': []}],
        }
        r = self.client.post(
            '/api/support/reports',
            json=self.report,
            headers={'X-OpenSAAB-Consent': 'support-report-v1'},
        )
        self.assertEqual(201, r.status_code)
        self.report_id = r.json()['report_id']
        self.video_headers = {
            'X-OpenSAAB-Consent': 'support-video-v1',
            'Content-Type': 'video/mp4',
        }

    def upload(self, data, report_id=None, headers=None):
        rid = self.report_id if report_id is None else report_id
        hdrs = self.video_headers if headers is None else headers
        return self.client.post(f'/api/support/reports/{rid}/video', content=data, headers=hdrs)

    def test_happy_path_idempotent_retry_and_admin_download(self):
        clip = fake_mp4(b'mp42', b'video-frame-bytes' * 64)
        digest = hashlib.sha256(clip).hexdigest()
        first = self.upload(clip)
        self.assertEqual(201, first.status_code, first.text)
        body = first.json()
        self.assertTrue(body['stored'])
        self.assertEqual(self.report_id, body['report_id'])
        self.assertEqual('OSV-' + digest[:16], body['video_id'])
        self.assertEqual(len(clip), body['size_bytes'])
        self.assertEqual(30, body['retention_days'])

        # Retrying the exact same bytes is idempotent and returns the same receipt.
        second = self.upload(clip)
        self.assertEqual(201, second.status_code, second.text)
        self.assertTrue(second.json()['already_stored'])
        self.assertEqual(body['video_id'], second.json()['video_id'])

        # Different clip for the same report is rejected with 409 Conflict.
        other = fake_mp4(b'isom', b'different-clip-data' * 32)
        conflict = self.upload(other)
        self.assertEqual(409, conflict.status_code)

        # Public GET is never exposed.
        self.assertEqual(405, self.client.get(f'/api/support/reports/{self.report_id}/video').status_code)

        # Admin routes require bearer auth and return metadata + raw MP4 bytes.
        meta_url = f'/api/admin/support/reports/{self.report_id}/video'
        dl_url = f'/api/admin/support/reports/{self.report_id}/video/download'
        self.assertEqual(401, self.client.get(meta_url).status_code)
        self.assertEqual(401, self.client.get(dl_url).status_code)

        auth = {'Authorization': 'Bearer test-only-admin'}
        meta = self.client.get(meta_url, headers=auth)
        self.assertEqual(200, meta.status_code)
        self.assertEqual(digest, meta.json()['sha256'])
        self.assertEqual(30, meta.json()['retention_days'])

        dl = self.client.get(dl_url, headers=auth)
        self.assertEqual(200, dl.status_code)
        self.assertEqual('video/mp4', dl.headers['content-type'])
        self.assertEqual('no-store', dl.headers['cache-control'])
        self.assertEqual(clip, dl.content)

    def test_consent_media_type_and_mp4_header_validation(self):
        clip = fake_mp4()
        # Missing consent
        self.assertEqual(400, self.upload(clip, headers={'Content-Type': 'video/mp4'}).status_code)
        # Wrong consent token (report token cannot authorize video)
        self.assertEqual(
            400,
            self.upload(clip, headers={'X-OpenSAAB-Consent': 'support-report-v1', 'Content-Type': 'video/mp4'}).status_code,
        )
        # Wrong Content-Type
        self.assertEqual(
            415,
            self.upload(clip, headers={'X-OpenSAAB-Consent': 'support-video-v1', 'Content-Type': 'application/octet-stream'}).status_code,
        )
        self.setUp()  # Fresh rate limit window for header checks
        # Non-MP4 bytes (ZIP, text, truncated)
        self.assertEqual(400, self.upload(b'PK\x03\x04not-an-mp4-clip-here').status_code)
        self.assertEqual(400, self.upload(b'short').status_code)
        self.assertEqual(400, self.upload(fake_mp4(b'EVIL')).status_code)

    def test_missing_or_expired_report(self):
        clip = fake_mp4()
        self.assertEqual(404, self.upload(clip, report_id='OS-' + '0' * 24).status_code)
        self.assertEqual(404, self.upload(clip, report_id='../etc/passwd').status_code)

        # Age report beyond 24h window -> 410 Gone
        key = f'support-reports/v1/{self.report_id}.json'
        self.store.modified[key] = datetime.datetime.now(datetime.timezone.utc) - datetime.timedelta(hours=25)
        self.assertEqual(410, self.upload(clip).status_code)

        # Missing LastModified fails closed -> 410 Gone
        self.store.modified[key] = None
        self.assertEqual(410, self.upload(clip).status_code)

        # Fresh LastModified but old created_utc (resubmitted old report) fails closed -> 410 Gone
        old_report = dict(self.report, created_utc='2025-01-01T00:00:00Z')
        r_old = self.client.post(
            '/api/support/reports',
            json=old_report,
            headers={'X-OpenSAAB-Consent': 'support-report-v1'},
        )
        self.assertEqual(201, r_old.status_code)
        self.assertEqual(410, self.upload(clip, report_id=r_old.json()['report_id']).status_code)

    def test_concurrent_race_returns_409_and_cleans_orphan(self):
        winner = fake_mp4(b'mp42', b'winner-clip-bytes' * 32)
        loser = fake_mp4(b'isom', b'loser-clip-bytes!' * 32)
        loser_key = f"support-videos/v1/{self.report_id}/{hashlib.sha256(loser).hexdigest()[:16]}.mp4"
        index_key = f'support-videos-index/v1/{self.report_id}.json'
        orig_put = self.store.put_object
        injected = {'done': False}

        def racing_put(**kw):
            # Simulate another worker winning the index lock right after loser uploads its MP4.
            if kw['Key'] == index_key and kw.get('IfNoneMatch') == '*' and not injected['done']:
                injected['done'] = True
                winner_digest = hashlib.sha256(winner).hexdigest()
                orig_put(
                    Bucket='private-test-bucket',
                    Key=index_key,
                    Body=(
                        '{"schema":1,"report_id":"' + self.report_id + '","video_id":"OSV-' + winner_digest[:16]
                        + '","sha256":"' + winner_digest + '","size_bytes":' + str(len(winner))
                        + ',"retention_days":30}'
                    ).encode(),
                    Metadata={},
                )
            return orig_put(**kw)

        self.store.put_object = racing_put
        r = self.upload(loser)
        self.assertEqual(409, r.status_code)
        self.assertNotIn(loser_key, self.store.objects)

    def test_size_limit_rejects_over_25_mib(self):
        # Declared Content-Length over 25 MiB is rejected before streaming
        oversized = fake_mp4(b'mp42', b'\x00' * (VIDEO_MAX_BYTES + 1))
        self.assertEqual(413, self.upload(oversized).status_code)

    def test_storage_failure_and_verification(self):
        clip = fake_mp4()
        self.store.fail_video_put = True
        r = self.upload(clip)
        self.assertEqual(503, r.status_code)
        self.assertNotIn('private storage detail', r.text)

        self.store.fail_video_put = False
        orig_head = self.store.head_object
        def bad_video_head(**kw):
            if kw['Key'].startswith('support-videos/'):
                return {'ContentLength': 0, 'Metadata': {}}
            return orig_head(**kw)
        self.store.head_object = bad_video_head
        self.assertEqual(503, self.upload(clip).status_code)

    def test_rate_limit(self):
        clip = fake_mp4()
        for _ in range(10):
            self.assertEqual(201, self.upload(clip).status_code)
        self.assertEqual(429, self.upload(clip).status_code)

    def test_admin_video_404_when_none_attached(self):
        auth = {'Authorization': 'Bearer test-only-admin'}
        self.assertEqual(404, self.client.get(f'/api/admin/support/reports/{self.report_id}/video', headers=auth).status_code)
        self.assertEqual(404, self.client.get(f'/api/admin/support/reports/{self.report_id}/video/download', headers=auth).status_code)

    def test_archive_opt_in_retention_and_validation(self):
        clip = fake_mp4(b'mp42', b'archive-opt-in-bytes' * 32)
        digest = hashlib.sha256(clip).hexdigest()
        # Reject unknown retention policy
        bad = self.upload(clip, headers={
            'X-OpenSAAB-Consent': 'support-video-v1',
            'X-OpenSAAB-Retention': 'forever',
            'Content-Type': 'video/mp4',
        })
        self.assertEqual(400, bad.status_code)

        # Explicit opt-in stores under support-videos-archive/v1/ with archive_opt_in=True, retention_days=0
        ok = self.upload(clip, headers={
            'X-OpenSAAB-Consent': 'support-video-v1',
            'X-OpenSAAB-Retention': 'archive-opt-in',
            'Content-Type': 'video/mp4',
        })
        self.assertEqual(201, ok.status_code, ok.text)
        body = ok.json()
        self.assertTrue(body['stored'])
        self.assertTrue(body['archive_opt_in'])
        self.assertEqual('archive_opt_in', body['retention_policy'])
        self.assertEqual(0, body['retention_days'])

        expected_key = f'support-videos-archive/v1/{self.report_id}/{digest[:16]}.mp4'
        self.assertIn(expected_key, self.store.objects)

        # Idempotent retry preserves opt-in metadata
        retry = self.upload(clip, headers={
            'X-OpenSAAB-Consent': 'support-video-v1',
            'X-OpenSAAB-Retention': 'archive-opt-in',
            'Content-Type': 'video/mp4',
        })
        self.assertEqual(201, retry.status_code)
        self.assertTrue(retry.json()['already_stored'])
        self.assertTrue(retry.json()['archive_opt_in'])
        self.assertEqual(0, retry.json()['retention_days'])

        # Admin metadata and download work seamlessly for opted-in archive videos
        auth = {'Authorization': 'Bearer test-only-admin'}
        meta = self.client.get(f'/api/admin/support/reports/{self.report_id}/video', headers=auth)
        self.assertEqual(200, meta.status_code)
        self.assertTrue(meta.json()['archive_opt_in'])
        self.assertEqual(expected_key, meta.json()['object_key'])

        dl = self.client.get(f'/api/admin/support/reports/{self.report_id}/video/download', headers=auth)
        self.assertEqual(200, dl.status_code)
        self.assertEqual(clip, dl.content)


if __name__ == '__main__':
    unittest.main()
