import contextlib
import fcntl
import hashlib
import importlib.util
import json
import os
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch
from program_identity import display

class IdentityInstallTests(unittest.TestCase):
    def test_packaged_identity_and_stale_name(self):
        with tempfile.TemporaryDirectory() as d:
            p=Path(d)/'build.json';m={'version':'0.2.30-preview.1','architecture':'x86_64','program_display_name':'OpenSAAB 0.2.30-preview.1 x86_64'};p.write_text(json.dumps(m));self.assertEqual(display(d),m['program_display_name'])
            m['program_display_name']='OpenSAAB';p.write_text(json.dumps(m))
            with self.assertRaises(ValueError):display(d)
    def test_install_repair_preservation_and_changed_attempt_rejection(self):
        spec=importlib.util.spec_from_file_location('linux_installer',Path(__file__).with_name('install.py'));module=importlib.util.module_from_spec(spec);spec.loader.exec_module(module)
        with tempfile.TemporaryDirectory() as d:
            base=Path(d);home=base/'home with spaces';home.mkdir();package=base/'package';app=package/'app';app.mkdir(parents=True)
            for name in ['launcher.py','tech2-emu']:(app/name).write_bytes(b'SYNTHETIC INSTALLER FIXTURE')
            version='0.2.30-preview.1';stem='OpenSAAB-'+version+'-linux-x86_64';m={'version':version,'architecture':'x86_64','installed_program_name':stem,'program_display_name':'OpenSAAB '+version+' x86_64','files':{p.name:hashlib.sha256(p.read_bytes()).hexdigest() for p in app.iterdir()}}
            (app/'build.json').write_text(json.dumps(m));module.HERE=package
            with patch.dict(os.environ,{'HOME':str(home),'XDG_DATA_HOME':str(home/'.local/share')}),patch.object(module.platform,'system',return_value='Linux'),patch.object(module.platform,'machine',return_value='x86_64'),patch.object(module.os,'geteuid',return_value=1000),patch.object(module.subprocess,'run',return_value=type('Result',(),{'returncode':0,'stdout':'','stderr':''})()),patch.object(module.shutil,'which',return_value=None),patch('sys.argv',['install.py']),contextlib.redirect_stdout(None):
                module.main();installed=home/'.local/opt'/stem;self.assertTrue(installed.is_dir());(installed/'launcher.py').unlink();module.main();self.assertTrue((installed/'launcher.py').is_file())
                original=(installed/'build.json').read_bytes();m['source_commit']='changed';(app/'build.json').write_text(json.dumps(m))
                with self.assertRaisesRegex(RuntimeError,'new full version'):module.main()
                self.assertEqual((installed/'build.json').read_bytes(),original)
                (app/'build.json').write_bytes(original);data=home/'.local/share/opensaab';data.mkdir(parents=True);(data/'keep.log').write_text('retain')
                with (data/'app.lock').open('w') as lock:
                    fcntl.flock(lock,fcntl.LOCK_EX|fcntl.LOCK_NB)
                    with self.assertRaisesRegex(RuntimeError,'Stop OpenSAAB'):module.main()
                with patch('sys.argv',['install.py','--uninstall']):module.main()
                self.assertEqual((data/'keep.log').read_text(),'retain');self.assertFalse(installed.exists())

if __name__=='__main__':unittest.main()
