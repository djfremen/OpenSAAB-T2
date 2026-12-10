// SPDX-License-Identifier: MPL-2.0
package com.opensaab.kline;
import android.content.*;import android.database.*;import android.net.Uri;import android.os.ParcelFileDescriptor;import android.provider.OpenableColumns;import java.io.*;
public final class ExportProvider extends ContentProvider{
 public boolean onCreate(){return true;}
 private File file(Uri u)throws FileNotFoundException{if(!(getContext().getPackageName()+".exports").equals(u.getAuthority())||u.getPathSegments().size()!=1||!u.getLastPathSegment().matches("OpenSAAB_KLine_[a-f0-9-]+\\.zip"))throw new FileNotFoundException();File p=new File(getContext().getFilesDir(),"exports"),f=new File(p,u.getLastPathSegment());try{if(!f.isFile()||!f.getCanonicalFile().getParentFile().equals(p.getCanonicalFile()))throw new FileNotFoundException();}catch(IOException e){throw new FileNotFoundException();}return f;}
 public ParcelFileDescriptor openFile(Uri u,String mode)throws FileNotFoundException{if(!"r".equals(mode))throw new FileNotFoundException();return ParcelFileDescriptor.open(file(u),ParcelFileDescriptor.MODE_READ_ONLY);}
 public String getType(Uri u){return "application/zip";}
 public Cursor query(Uri u,String[] p,String s,String[] a,String sort){try{File f=file(u);MatrixCursor c=new MatrixCursor(new String[]{OpenableColumns.DISPLAY_NAME,OpenableColumns.SIZE});c.addRow(new Object[]{f.getName(),f.length()});return c;}catch(Exception e){return null;}}
 public Uri insert(Uri u,ContentValues v){throw new UnsupportedOperationException();}public int update(Uri u,ContentValues v,String s,String[]a){throw new UnsupportedOperationException();}public int delete(Uri u,String s,String[]a){throw new UnsupportedOperationException();}
}
