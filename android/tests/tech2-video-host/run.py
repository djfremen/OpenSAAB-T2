#!/usr/bin/env python3
# SPDX-License-Identifier: MPL-2.0
"""Exercise the application's video store in a private temporary directory, without Android."""
import os
from pathlib import Path
import subprocess
import tempfile

here = Path(__file__).resolve().parent
store_src = here.parents[1] / 'shared/com/opensaab/usb/Tech2VideoStore.java'
upload_src = here.parents[1] / 'shared/com/opensaab/usb/Tech2VideoUpload.java'
jdk = Path(os.environ.get('JAVA_HOME', '/Applications/Android Studio.app/Contents/jbr/Contents/Home'))
with tempfile.TemporaryDirectory(prefix='opensaab-video-host-') as tmp:
    subprocess.run([jdk / 'bin/javac', '--release', '8', '-Xlint:all,-options', '-Werror', '-proc:none',
                    '-d', tmp, store_src, upload_src, here / 'Tech2VideoHost.java', here / 'Tech2VideoUploadHost.java'],
                   cwd=tmp, check=True)
    subprocess.run([jdk / 'bin/java', '-Duser.timezone=Asia/Kathmandu', '-Duser.language=ar',
                    '-Duser.country=EG', '-cp', tmp, 'com.opensaab.usb.Tech2VideoHost', tmp],
                   cwd=tmp, check=True)
    subprocess.run([jdk / 'bin/java', '-Duser.timezone=Asia/Kathmandu', '-Duser.language=ar',
                    '-Duser.country=EG', '-cp', tmp, 'com.opensaab.usb.Tech2VideoUploadHost', tmp],
                   cwd=tmp, check=True)
