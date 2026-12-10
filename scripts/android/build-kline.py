#!/usr/bin/env python3
# SPDX-License-Identifier: MPL-2.0
"""Build a targeted K-Line-only APK and retain exact native/source provenance."""
import argparse, hashlib, json, os, shutil, subprocess, tomllib, zipfile
from pathlib import Path
p=argparse.ArgumentParser(description=__doc__)
p.add_argument('--arch',choices=['arm64','arm32'],required=True)
p.add_argument('--output',type=Path,required=True)
p.add_argument('--contract',type=Path,required=True)
a=p.parse_args()
repo=Path(__file__).resolve().parents[2]
crate=repo/'shared/kline-startup'
version=tomllib.loads((crate/'Cargo.toml').read_text())['package']['version']
if (repo/'.git').exists():
 if subprocess.check_output(['git','status','--porcelain'],cwd=repo,text=True).strip():raise SystemExit('Commit reviewed source before packaging')
 revision=subprocess.check_output(['git','rev-parse','HEAD'],cwd=repo,text=True).strip()
else:
 snapshot=json.loads((repo/'source-snapshot.json').read_text())
 for item in snapshot['files']:
  f=repo/item['path']
  if hashlib.sha256(f.read_bytes()).hexdigest()!=item['sha256']:raise SystemExit('Source snapshot mismatch: '+item['path'])
 revision=snapshot['source_revision']
abi,target,machine,elfclass,clang={
 'arm64':('arm64-v8a','aarch64-linux-android',183,2,'aarch64-linux-android26-clang'),
 'arm32':('armeabi-v7a','armv7-linux-androideabi',40,1,'armv7a-linux-androideabi26-clang')}[a.arch]
out=a.output.resolve();out.mkdir(parents=True,exist_ok=True)
name=f'OpenSAAB-{version}-android-{a.arch}'
apk=out/(name+'.apk')
if apk.exists():raise SystemExit('Refusing to replace an existing application attempt')
sdk=Path(os.environ.get('ANDROID_HOME',str(Path.home()/'Library/Android/sdk')))
jdk=Path(os.environ.get('JAVA_HOME','/Applications/Android Studio.app/Contents/jbr/Contents/Home'))
bt=sdk/'build-tools/36.0.0';android=sdk/'platforms/android-36/android.jar'
ndk=sdk/'ndk/android-ndk-r29/toolchains/llvm/prebuilt/darwin-x86_64/bin'
env=dict(os.environ,JAVA_HOME=str(jdk),PATH=str(jdk/'bin')+os.pathsep+os.environ['PATH'])
env['CARGO_TARGET_'+target.upper().replace('-','_')+'_LINKER']=str(ndk/clang)
def run(*args,**kwargs):return subprocess.run(list(map(str,args)),env=env,check=True,**kwargs)
def sha(f):return hashlib.sha256(Path(f).read_bytes()).hexdigest()
run('cargo','build','--offline','--locked','--release','--manifest-path',crate/'Cargo.toml','--target',target)
native=crate/'target'/target/'release/opensaab-kline'
h=native.read_bytes()[:20]
assert h[:5]==b'\x7fELF'+bytes([elfclass]) and int.from_bytes(h[18:20],'little')==machine
gate=json.loads(run('cargo','run','--offline','--locked','--quiet','--manifest-path',crate/'Cargo.toml','--','--print-allowlist',capture_output=True,text=True).stdout)
work=out/'build';classes=work/'classes';classes.mkdir(parents=True,exist_ok=True)
run(jdk/'bin/javac','-source','8','-target','8','-Xlint:-options','-classpath',android,'-d',classes,*sorted((repo/'android/kline/com/opensaab/kline').glob('*.java')))
run(bt/'d8','--min-api','26','--lib',android,'--output',work,*classes.rglob('*.class'))
label=f'OpenSAAB {version} Android ({"64-bit" if a.arch=="arm64" else "32-bit Legacy"})'
package='com.opensaab.kline.'+a.arch
manifest=work/'AndroidManifest.xml'
manifest.write_text(f'''<manifest xmlns:android="http://schemas.android.com/apk/res/android" package="{package}" android:versionCode="{3000000+int(version.rsplit('.',1)[1])}" android:versionName="{version}">
 <uses-sdk android:minSdkVersion="26" android:targetSdkVersion="36"/>
 <uses-feature android:name="android.hardware.usb.host" android:required="true"/>
 <uses-permission android:name="android.permission.INTERNET"/>
 <application android:label="{label}" android:icon="@mipmap/ic_launcher" android:allowBackup="false" android:debuggable="true" android:extractNativeLibs="true" android:usesCleartextTraffic="false" android:theme="@android:style/Theme.Material.NoActionBar">
  <activity android:name="com.opensaab.kline.MainActivity" android:exported="true" android:launchMode="singleTask" android:configChanges="orientation|screenSize|keyboardHidden"><intent-filter><action android:name="android.intent.action.MAIN"/><category android:name="android.intent.category.LAUNCHER"/></intent-filter></activity>
  <provider android:name="com.opensaab.kline.ExportProvider" android:authorities="{package}.exports" android:exported="false" android:grantUriPermissions="true"/>
 </application></manifest>''')
unsigned=work/'unsigned.apk'
run(bt/'aapt','package','-f','-M',manifest,'-S',repo/'android/tech2-app/res','-I',android,'-F',unsigned)
build={'product':'OpenSAAB','version':version,'source_revision':revision,'platform':'android','architecture':a.arch,'abi':abi,
 'native_sha256':sha(native),'interface_contract_sha256':sha(a.contract),'profile':gate['profile'],
 'scope':'K-Line startup VIN only; petrol OG9-3 T7, Chipsoft Pro reported firmware1.5.2; physical qualification pending',
 'security_access':{'policy':'security-access-password-1','mode':'unavailable'},'no_can_module':True,'private_targeted_dev':True}
metadata=json.loads(run('cargo','metadata','--offline','--locked','--manifest-path',crate/'Cargo.toml','--format-version','1',capture_output=True,text=True).stdout)
notices={}
for dep in metadata['packages']:
 if dep['name']=='opensaab-kline-startup':continue
 for f in Path(dep['manifest_path']).parent.iterdir():
  if f.is_file() and f.name.upper().startswith(('LICENSE','COPYING','COPYRIGHT','NOTICE')):
   notices['assets/legal/'+dep['name']+'-'+dep['version']+'/'+f.name]=f
with zipfile.ZipFile(unsigned,'a') as z:
 z.write(work/'classes.dex','classes.dex');z.write(native,f'lib/{abi}/libopensaab_kline.so')
 z.writestr('assets/build.json',json.dumps(build));z.writestr('assets/gate.json',json.dumps(gate))
 z.write(a.contract,'assets/interface-contract.json');z.write(repo/'LICENSE','assets/legal/LICENSE')
 for n,f in notices.items():z.write(f,n)
aligned=work/'aligned.apk';run(bt/'zipalign','-f','4',unsigned,aligned)
run(bt/'apksigner','sign','--ks',Path.home()/'.android/debug.keystore','--ks-pass','pass:android','--out',apk,aligned)
run(bt/'apksigner','verify',apk)
with zipfile.ZipFile(apk) as z:
 assert [n for n in z.namelist() if n.startswith('lib/')]==[f'lib/{abi}/libopensaab_kline.so']
 assert not any(n.endswith(('.bin','.dwn')) or 'candi' in n.lower() for n in z.namelist())
 build['apk_native_sha256']=hashlib.sha256(z.read(f'lib/{abi}/libopensaab_kline.so')).hexdigest()
 assert build['apk_native_sha256']==sha(native)
build.update(artifact_sha256=sha(apk),artifact_bytes=apk.stat().st_size,installed_verification='pending',vehicle_verification='pending')
(out/(name+'-manifest.json')).write_text(json.dumps(build,indent=2)+'\n')
with zipfile.ZipFile(out/(name+'-native.zip'),'w',zipfile.ZIP_DEFLATED) as z:
 z.write(native,f'lib/{abi}/libopensaab_kline.so');z.writestr('manifest.json',json.dumps(build,indent=2))
print(apk)
