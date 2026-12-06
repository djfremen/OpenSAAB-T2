// SPDX-License-Identifier: MPL-2.0
using System;
using System.IO;
using System.Text;
static class BoundedConsoleLogTests
{
    public static void Run()
    {
        string root=Path.Combine(Path.GetTempPath(),"opensaab-console-test-"+Guid.NewGuid().ToString("N"));Directory.CreateDirectory(root);
        try{
            string path=Path.Combine(root,"console.log");
            using(var log=new BoundedConsoleLog(path,32)){
                for(int i=0;i<30;i++)log.WriteLine("évidence "+i);
                log.WriteLine("FINAL CLEANUP");
            }
            var combined=new MemoryStream();
            for(int i=3;i>=0;i--){string p=i==0?path:path+"."+i;if(File.Exists(p)){
                byte[] bytes=File.ReadAllBytes(p);if(bytes.Length>32)throw new Exception("Console segment exceeded byte limit");combined.Write(bytes,0,bytes.Length);
            }}
            string text=Encoding.UTF8.GetString(combined.ToArray());
            if(!text.Contains("FINAL CLEANUP")||text.Contains("évidence 0"))throw new Exception("Final output lost or old history not bounded");
            if(Directory.GetFiles(root).Length!=4)throw new Exception("Unexpected rotation segment count");
        }finally{Directory.Delete(root,true);}
    }
}
