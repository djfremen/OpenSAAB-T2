// SPDX-License-Identifier: MPL-2.0
using System;
using System.IO;
using System.Text;

// Always drain the child pipe; retain the newest bytes after the first segment.
sealed class BoundedConsoleLog : IDisposable
{
    readonly string path;readonly int limit;FileStream file;int bytes;
    public BoundedConsoleLog(string path,int limit=16*1024*1024)
    {
        if(limit<=0)throw new ArgumentOutOfRangeException("limit");
        this.path=path;this.limit=limit;file=new FileStream(path,FileMode.CreateNew,FileAccess.Write,FileShare.Read);
    }
    public void WriteLine(string line)
    {
        byte[] data=Encoding.UTF8.GetBytes(line+Environment.NewLine);int offset=0;
        while(offset<data.Length){
            if(bytes==limit){
                file.Dispose();file=null;
                if(File.Exists(path+".3"))File.Delete(path+".3");
                for(int i=2;i>=1;i--)if(File.Exists(path+"."+i))File.Move(path+"."+i,path+"."+(i+1));
                File.Move(path,path+".1");file=new FileStream(path,FileMode.CreateNew,FileAccess.Write,FileShare.Read);bytes=0;
            }
            int count=Math.Min(limit-bytes,data.Length-offset);file.Write(data,offset,count);offset+=count;bytes+=count;
        }
        file.Flush();
    }
    public void Dispose(){if(file!=null){file.Dispose();file=null;}}
}
