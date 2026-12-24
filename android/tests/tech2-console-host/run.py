#!/usr/bin/env python3
# SPDX-License-Identifier: MPL-2.0
"""Compile the real log and trace model in a disposable directory. No Android or JNI runtime."""
import os
from pathlib import Path
import subprocess
import tempfile


here = Path(__file__).resolve().parent
src = here.parents[1] / 'tech2-dev/com/opensaab/usb'
jdk = Path(os.environ.get('JAVA_HOME', '/Applications/Android Studio.app/Contents/jbr/Contents/Home'))
sources = [src / ('Tech2' + name + '.java')
           for name in ('Console', 'Cable', 'Trace', 'Read', 'Native', 'Port', 'Status', 'Exchange')]
with tempfile.TemporaryDirectory(prefix='opensaab-console-') as tmp:
    subprocess.run([jdk / 'bin/javac', '--release', '8', '-encoding', 'UTF-8', '-proc:none',
                    '-Xlint:all,-options', '-Werror', '-d', tmp, *sources, here / 'Tech2ConsoleTest.java'],
                   cwd=tmp, check=True)
    subprocess.run([jdk / 'bin/java', '-Duser.timezone=Asia/Kathmandu', '-Duser.language=ar',
                    '-Duser.country=EG', '-cp', tmp, 'com.opensaab.usb.Tech2ConsoleTest'],
                   cwd=tmp, check=True)
