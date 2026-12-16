#!/usr/bin/env python3
# SPDX-License-Identifier: MPL-2.0
"""Test recovery using a disposable host directory with synthetic files only."""
import os
from pathlib import Path
import subprocess
import tempfile

here = Path(__file__).resolve().parent
src = here.parents[1] / 'tech2-dev/com/opensaab/usb/Tech2Recovery.java'
jdk = Path(os.environ.get('JAVA_HOME', '/Applications/Android Studio.app/Contents/jbr/Contents/Home'))
with tempfile.TemporaryDirectory() as tmp:
    subprocess.run([jdk / 'bin/javac', '-d', tmp, src, here / 'Tech2RecoveryTest.java'], check=True)
    subprocess.run([jdk / 'bin/java', '-cp', tmp, 'com.opensaab.usb.Tech2RecoveryTest', tmp], check=True)
