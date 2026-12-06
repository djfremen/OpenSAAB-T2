# SPDX-License-Identifier: MPL-2.0
"""Read-only Android/NoMoreGlobal security-data status. Never grants ECU access."""
import hashlib
import re
from datetime import datetime, timezone
from pathlib import Path

SIZE, OFFSET = 714, 0xfe0000
EXPLANATION = 'Fresh means written less than 3 hours ago; Stale means 3 hours or older. This is an age reminder, not a confirmed vehicle-access expiry. Follow the firmware if it requests security access again.'
STATES = {'INIT_AUTH': ('[INIT_AUTH]', 'Security data cleared. Collect fresh data from the vehicle.', '#9ed8ff'), 'PRE_AUTH': ('[PRE-AUTH]', 'Vehicle data collected. Security response has not been written.', '#ffd77c'), 'POST_AUTH': ('[POST-AUTH]', 'Processed security data is present. Continue in the firmware.', '#9fe0b5'), 'INVALID': ('[INVALID]', 'Security data does not match a recognized state.', '#ffb59a'), 'UNAVAILABLE': ('[N/A]', 'No readable security data yet.', '#bdcbd8')}
def analyze(data):
    if data is None or len(data) < SIZE: return 'UNAVAILABLE'
    vin, key = data[0x14:0x25], data[0x26:0x2e]
    if vin == b'\xff'*17 and key == b'\xff'*8 and int.from_bytes(data[0x30:0x32], 'big') in (0,65535): return 'INIT_AUTH'
    chars = bytes(c for c in vin if c not in (0,255))
    if chars and all(c in b'ABCDEFGHJKLMNPRSTUVWXYZ0123456789' for c in chars):
        if key == b'\xff'*8: return 'PRE_AUTH'
        if key != bytes(8): return 'POST_AUTH'
    return 'INVALID'
def instant(s):
    d=datetime.fromisoformat(s.replace('Z','+00:00'))
    if d.tzinfo is None: raise ValueError('Missing timezone')
    return d.timestamp()
def evaluate(data, receipt=None, now=None, vehicle=None):
    state=analyze(data); label, explanation, color=STATES[state]
    age='Age unknown'; timestamp='Timestamp unavailable'
    vin = bytes(data[0x14:0x25]) if data is not None and len(data)>=SIZE else b''
    valid_vin=bool(re.fullmatch(rb'[A-HJ-NPR-Z0-9]{17}',vin))
    if vehicle and state!='INIT_AUTH' and (not valid_vin or vin.decode('ascii')!=vehicle):
        state='UNAVAILABLE';label,explanation,color=STATES[state];explanation='Security data belongs to another or unverified vehicle.'
    r=receipt or {}
    try:
        receipt_valid = r.get('schema')=='1' and valid_vin and r.get('vehicle_hash')==hashlib.sha256(vin).hexdigest() and r.get('stage') in ('processing','processed','imported','failed')
        if receipt_valid:
            instant(r['started_utc'])
            for field in ('pre_auth_utc','processed_utc','imported_utc','failed_utc'):
                if field in r: instant(r[field])
        if receipt_valid and state=='POST_AUTH' and r.get('stage')=='imported' and r.get('ssa_hash')==hashlib.sha256(data).hexdigest():
            instant(r['started_utc']); instant(r['processed_utc']); imported=instant(r['imported_utc'])
            seconds=(datetime.now(timezone.utc).timestamp() if now is None else now)-imported
            if seconds>=0:
                age='Fresh' if seconds<10800 else 'Stale';timestamp='Post-auth written · '+r['imported_utc']
                if age=='Stale':color='#ffd77c'
        elif receipt_valid and state=='PRE_AUTH' and r.get('stage') in ('processing','processed','failed') and r.get('pre_auth_utc'):
            instant(r['pre_auth_utc']);timestamp='Pre-auth collected · '+r['pre_auth_utc']
    except (ValueError,KeyError,TypeError,AttributeError,OverflowError): pass
    summary='Security: '+label+(' · cleared' if state=='INIT_AUTH' else ' · '+age if state=='POST_AUTH' else '')
    return dict(state=state,age=age,timestamp=timestamp,summary=summary,color=color,details=summary+'\n'+explanation+'\n'+timestamp+'\n\n'+EXPLANATION+'\nThis is card data, not confirmation of current vehicle authorization.')
def read(card, receipt, vehicle=None):
    try:
        with Path(card).open('rb') as f:f.seek(OFFSET);data=f.read(SIZE)
    except (OSError,TypeError):data=None
    props={}
    try:
        text=Path(receipt).read_text() if Path(receipt).stat().st_size<=8192 else ''
        for line in text.splitlines():
            if not line.startswith(('#','!')) and '=' in line:
                k,v=line.split('=',1);props[k]=v.replace('\\:',':')
    except (OSError,TypeError,UnicodeError,ValueError):pass
    return evaluate(data,props,vehicle=vehicle)
