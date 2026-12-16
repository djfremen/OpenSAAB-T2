"""Resolve pinned AndroidX review dependencies for the existing SDK-only APK builds.

Gradle is the dependency resolver, not a second manually maintained Maven list.
The resulting AAR resources/R classes are also included in command-line test APKs.
"""
import hashlib, json, os, shutil, subprocess, xml.etree.ElementTree as ET, zipfile
from pathlib import Path

def verify_artifacts(artifacts, lock):
    """Fail closed on both resolver graph changes and changed AAR/JAR bytes."""
    if lock.get('schema')!=1:raise ValueError('Unknown Android dependency lock schema')
    expected={(x['coordinate'],x['filename']):x['sha256'] for x in lock['artifacts']}
    actual={}
    receipt=[]
    for item in artifacts:
        path=Path(item['path']);key=(item['coordinate'],path.name)
        digest=hashlib.sha256(path.read_bytes()).hexdigest()
        if key in actual and actual[key]!=digest:raise ValueError('Conflicting Android dependency bytes: '+str(key))
        actual[key]=digest
        receipt.append({**item,'filename':path.name,'bytes':path.stat().st_size,'sha256':digest})
    if actual!=expected:raise ValueError('Resolved Android dependency inputs differ from report-dependencies.lock.json')
    return receipt

class ReportDependencies:
    def __init__(self, repo, output, env, *, cached_manifest=None, offline=False):
        self.repo, self.output, self.env = repo, output, env
        manifest = output / 'report-dependencies.json'
        if cached_manifest is not None:
            # Only reuse the exported paths. The graph and every byte are still
            # checked below against this checkout's locked artifact set.
            shutil.copyfile(cached_manifest, manifest)
        else:
            resolver_env = dict(env)
            java = os.environ.get('OPENSAAB_GRADLE_JAVA_HOME')
            if not java:
                java = subprocess.check_output(['/usr/libexec/java_home', '-v', '21'], text=True).strip()
            resolver_env['JAVA_HOME'] = java
            subprocess.run([str(repo/'gradlew'), ':app:exportReportDependencies',
                            '-PreportDependencyOutput='+str(manifest), '--console=plain',
                            *(['--offline'] if offline else [])],
                           cwd=repo, env=resolver_env, check=True)
        artifacts = json.loads(manifest.read_text())
        lock_path=repo/'android/tech2-app/report-dependencies.lock.json'
        receipt=verify_artifacts(artifacts,json.loads(lock_path.read_text()))
        retained=output/'report-inputs';retained.mkdir(exist_ok=True)
        for item in receipt:
            destination=retained/(item['coordinate'].replace(':','_')+'-'+item['filename'])
            shutil.copy2(item['path'],destination)
            item['retained_path']=str(destination.relative_to(output))
        (output/'report-dependency-receipt.json').write_text(json.dumps({
            'schema':1,'lock_sha256':hashlib.sha256(lock_path.read_bytes()).hexdigest(),
            'artifacts':receipt},indent=2)+'\n')
        self.jars, self.resources, self.packages = [], [], []
        extracted = output/'report-libraries';shutil.rmtree(extracted,ignore_errors=True);extracted.mkdir()
        for path in dict.fromkeys(a['path'] for a in artifacts):
            path=Path(path)
            if path.suffix=='.jar':self.jars.append(path);continue
            directory=extracted/path.stem;directory.mkdir()
            with zipfile.ZipFile(path) as aar:aar.extractall(directory)
            for jar in [directory/'classes.jar',*sorted((directory/'libs').glob('*.jar'))]:
                if jar.exists():self.jars.append(jar)
            if (directory/'res').is_dir():self.resources.append(directory/'res')
            package=ET.parse(directory/'AndroidManifest.xml').getroot().get('package')
            if package:self.packages.append(package)
        self.generated=output/'report-generated';shutil.rmtree(self.generated,ignore_errors=True);self.generated.mkdir()

    def package(self,bt,jar,manifest,resources,unsigned):
        compiled=[]
        for i,directory in enumerate([*self.resources,resources]):
            target=self.output/('report-res-'+str(i)+'.zip')
            subprocess.run([str(bt/'aapt2'),'compile','--dir',str(directory),'-o',str(target)],env=self.env,check=True)
            compiled.extend(['-R',str(target)])
        subprocess.run([str(bt/'aapt2'),'link','-o',str(unsigned),'--manifest',str(manifest),
                        '-I',str(jar),'--java',str(self.generated),'--extra-packages',':'.join(self.packages),
                        '--auto-add-overlay',*compiled],env=self.env,check=True)

    def compile(self,jdk,jar,classes,sources):
        cp=os.pathsep.join(map(str,[jar,*self.jars]))
        subprocess.run([str(jdk/'bin/javac'),'-source','8','-target','8','-cp',cp,'-d',str(classes),
                        *map(str,sources),*map(str,self.generated.rglob('*.java'))],env=self.env,check=True)

    def dex(self,bt,jar,classes):
        for stale in self.output.glob('classes*.dex'):stale.unlink()
        subprocess.run([str(bt/'d8'),'--min-api','26','--lib',str(jar),'--output',str(self.output),
                        *map(str,classes.rglob('*.class')),*map(str,self.jars)],env=self.env,check=True)

    def add_runtime_resources(self, apk):
        # Match Gradle's runtime resources without permitting arbitrary .bin payloads.
        expected=json.loads((self.repo/'android/shared/kotlin-runtime-resources.json').read_text())
        found={}
        for jar in self.jars:
            with zipfile.ZipFile(jar) as source:
                for name in expected.keys() & set(source.namelist()):
                    data=source.read(name)
                    if hashlib.sha256(data).hexdigest()!=expected[name]:
                        raise ValueError('Pinned Kotlin runtime resource changed: '+name)
                    found[name]=data
        if found.keys()!=expected.keys():raise ValueError('Missing pinned Kotlin runtime resources')
        for name,data in found.items():apk.writestr(name,data,compress_type=zipfile.ZIP_DEFLATED)
