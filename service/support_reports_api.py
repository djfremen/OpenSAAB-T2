# SPDX-License-Identifier: MPL-2.0
"""Small private support inbox using the collector's existing S3/R2 client."""
import datetime
import hashlib
import json
import logging
import re
import secrets
import tempfile
import threading
import time
from collections import deque
from fastapi import APIRouter, HTTPException, Request
from fastapi.responses import StreamingResponse
from starlette.concurrency import run_in_threadpool

MAX_BYTES = 65536
USB_EVENTS=set('PROCESS_START FOREGROUND BACKGROUND ATTACHED DETACHED INVENTORY INVENTORY_ERROR RECEIVER_ERROR REPORT_SNAPSHOT ATTEMPT_START PERMISSION_CHECK PERMISSION_REQUEST PERMISSION_RESULT PROFILE_CHECK USB_OPEN CONFIG_READ CONFIG_SELECT CONFIG_INTERFACE_CLAIM CONFIG_INTERFACE_RELEASE STARTUP_WAIT STARTUP_READY INTERFACE_CLAIM TRANSPORT_START INITIALIZATION_FAILED USB_CLOSED DETECTOR_REFRESH DETECTOR_ERROR'.split())
USB_NUMBERS={'device_slot','usb_vendor_id','usb_product_id','device_count','candidate_count','configuration_value','requested_configuration','result_code','interface_id'}
def validate_usb_tracking(value):
    def obj(v,allowed,required=()):
        if not isinstance(v,dict) or set(v)-set(allowed) or set(required)-set(v):raise ValueError('Invalid USB tracking object')
    def integer(v,minimum=0,maximum=65535):
        if type(v) is not int or not minimum<=v<=maximum:raise ValueError('Invalid USB tracking number')
    def uuid(v):
        if not isinstance(v,str) or not re.fullmatch(r'[a-f0-9]{8}-(?:[a-f0-9]{4}-){3}[a-f0-9]{12}',v):raise ValueError('Invalid USB tracking identifier')
    obj(value,{'schema','scope','tracking_runs'},{'schema','scope','tracking_runs'})
    if type(value['schema']) is not int or value['schema']!=1 or value['scope']!='process_lifetime_foreground_poll':raise ValueError('Invalid USB tracking schema')
    runs=value['tracking_runs']
    if not isinstance(runs,list) or len(runs)>2:raise ValueError('Invalid USB tracking runs')
    for run in runs:
        obj(run,{'tracking_id','version','created_utc','dropped_events','usb_events'},{'tracking_id','version','created_utc','dropped_events','usb_events'})
        uuid(run['tracking_id']);integer(run['dropped_events'],0,2147483647)
        if not isinstance(run['version'],str) or not re.fullmatch(r'[A-Za-z0-9.+-]{1,96}',run['version']):raise ValueError('Invalid USB tracking version')
        stamp=run['created_utc']
        if not isinstance(stamp,str) or len(stamp)>40:raise ValueError('Invalid USB tracking time')
        try:
            if datetime.datetime.fromisoformat(stamp.replace('Z','+00:00')).tzinfo is None:raise ValueError()
        except (ValueError,TypeError):raise ValueError('Invalid USB tracking time')
        events=run['usb_events']
        if not isinstance(events,list) or len(events)>64:raise ValueError('Invalid USB tracking event count')
        for event in events:
            obj(event,USB_NUMBERS|{'usb_event','elapsed_ms','attempt_id','permission_granted'},{'usb_event','elapsed_ms'})
            if not isinstance(event['usb_event'],str) or event['usb_event'] not in USB_EVENTS:raise ValueError('Invalid USB tracking event')
            integer(event['elapsed_ms'],0,2**53-1)
            for key in USB_NUMBERS & event.keys():integer(event[key],-1)
            if 'attempt_id' in event:uuid(event['attempt_id'])
            if 'permission_granted' in event and type(event['permission_granted']) is not bool:raise ValueError('Invalid USB tracking permission')
# Only fields produced by the reviewed Android support report. No raw logs or files.
FIELDS = set('''format created_utc description build_profile apk_abi app version version_code
android_api device_model abis privacy recent_sessions adapter modified_utc logs source
file_bytes tail_only event_counts USB_OPEN USB_CLOSED USB_TX USB_RX CAN_TX CAN_RX
TIMEOUT DISCONNECT PANIC ERROR FAILED emulator_outcome exit_code
instructions pc host_cancelled_operations status connection_attempts stage outcome reason
elapsed_ms stages usb_vendor_id usb_product_id attempt_id android_process_exits timestamp_ms
pss_kib rss_kib last-app-crash.json last-app-error.json utc kind exception_class stack unavailable'''.split())
FIELDS.add('NEGATIVE RESPONSE')
FIELDS.add('usb_tracking')
FIELDS.update('emulator_health heartbeat_age_ms input_wait_ms ui_delay_ms'.split())
FIELDS.update('''security_processing security_reset started_utc processed_utc imported_utc
failed_utc request_id provider vehicle_access_verified cleared_utc'''.split())
FIELDS.update('''device_resources native_performance performance_schema sample_interval_ms sample_count
first_frame_observed_ms complete samples cpu_ms peak_rss_kib minor_faults major_faults
ram_total_kib ram_available_kib swap_free_kib frame_age_ms ram_total_bytes ram_available_bytes
low_memory_threshold_bytes system_low_memory app_heap_used_bytes app_heap_limit_bytes
app_native_heap_bytes storage_free_bytes display_width_px display_height_px density_dpi runtime_cpu_count'''.split())

# Desktop shells (macOS/Windows/Linux) share one Rust collector with the same privacy rules.
FIELDS.update('''platform arch build os_version startup native_boot_ms session_end guest_crash
message'''.split())
ANDROID_APPS = ('com.opensaab.tech2', 'com.opensaab.tech2.headunit32')
DESKTOP_APP = 'com.opensaab.desktop'
IOS_APP = 'com.opensaab.t2.ios.preview'
FIELDS.update('model failure_stage'.split())
# Where a native Rust panic happened. Its inner keys are checked here, not added to FIELDS,
# so "file"/"line" stay invalid everywhere else. The panic message is never accepted.
FIELDS.add('panic_location')
PANIC_FILE = re.compile(r'[A-Za-z0-9_.+-]{1,80}(?:/[A-Za-z0-9_.+-]{1,80}){0,2}')

def validate_panic_location(v):
    if (not isinstance(v, dict) or set(v) != {'file', 'line', 'column', 'thread'}
            or not isinstance(v['file'], str) or not PANIC_FILE.fullmatch(v['file'])
            or any(part in ('.', '..') for part in v['file'].split('/'))
            or any(type(v[k]) is not int or not 0 <= v[k] <= 999999 for k in ('line', 'column'))
            or not isinstance(v['thread'], str) or not re.fullmatch(r'[A-Za-z0-9_.:<> -]{0,64}', v['thread'])):
        raise ValueError('Invalid panic location')
IOS_FAILURE_STAGES = {'unexpected_emulator_exit','emulator_heartbeat_missing','input_without_display_response','ui_unresponsive','session_interrupted'}

# Reviewed Android diagnostic candidate: fixed labels and bounded lifecycle evidence.
FIELDS.update('''firmware_version session_id diagnostic_events event failure_category failure_categories
category tail_line incident_relation orientation_start orientation_end pause_count resume_count'''.split())
FIELDS.update('security_status auth_status freshness observed_utc status_utc'.split())
DIAGNOSTIC_EVENTS = set('WRITE_ACCESS_REQUESTED WRITE_ACCESS_DECLINED WRITE_ACCESS_CONSENTED WRITE_SESSION_STARTED UNSUPPORTED_OPERATION START EXPECTED_STOP UNEXPECTED_EXIT PAUSED RESUMED SECURITY_COLLECTION_REQUESTED SECURITY_PROCESS_REQUESTED SECURITY_IMPORTED RESTART_REQUESTED'.split())
FAILURE_CATEGORIES = set('unclassified adapter_firmware_not_validated native_mode_mismatch usb_layout_not_validated usb_open_denied usb_interface_claim_failed usb_startup_drain_failed local_bridge_auth_failed usb_write_incomplete usb_read_detached local_bridge_disconnected command_policy_rejected firmware_missing adapter_status_error adapter_deadline adapter_reopen_required session_time_limit adapter_cleanup_incomplete adapter_startup_failed'.split())

# MDI fixed-vocabulary outcome, validated independently from arbitrary report fields.
FIELDS.update({'mdi_outcome','native_cleanup'})
MDI_STAGES = set('adapter_identity firmware_setup handshake identifying firmware transport_loop'.split())
MDI_CATEGORIES = set('none operator_stop mdi_discovery_timeout mdi_discovery_transport_ended mdi_firmware_setup_needed mdi_management_bootstrap_failed mdi_vin_read_failed mdi_firmware_exit mdi_transport_timeout mdi_transport_error'.split())
MDI_MANAGEMENT_REASONS = set('tcp_connect io_or_timeout reply_decode pdu_absent pdu_version_mismatch pdu_already_running registration_rejected start_rejected release_failed other'.split())
FAILURE_CATEGORIES.update(MDI_CATEGORIES - {'none','operator_stop'})
FAILURE_CATEGORIES.update('mdi_usb_config_failed mdi_interface_claim_failed mdi_rndis_failed nano_serial_disconnected nano_rx_status_frame nano_rx_flags_error nano_extended_can_id nano_session_budget nano_native_stopped nano_rx_unverified'.split())
FAILURE_CATEGORIES.update('programming_safety_paused chipsoft_rx_flags_unverified chipsoft_rx_queue_full chipsoft_tx_queue_full chipsoft_completion_queue_full candi_receive_staging_full chipsoft_tx_reply_unexpected candi_electrical_route_unsupported chipsoft_rx_budget_exceeded chipsoft_worker_ended chipsoft_reply_sequence_unexpected'.split())
def validate_native_cleanup(v):
    keys={'schema','source','cleanup_replies_ok','cleanup_replies_total','serial_closed','cleanup_confirmed','cleanup_skipped_reason'}
    if not isinstance(v,dict) or set(v)-keys or type(v.get('schema')) is not int or v['schema']!=1 or v.get('source')!='native':
        raise ValueError('Invalid native cleanup')
    for k in ('cleanup_replies_ok','cleanup_replies_total'):
        if k in v and (type(v[k]) is not int or not 0<=v[k]<=6): raise ValueError('Invalid cleanup count')
    for k in ('serial_closed','cleanup_confirmed'):
        if k in v and type(v[k]) is not bool: raise ValueError('Invalid cleanup boolean')
    if 'cleanup_skipped_reason' in v and v['cleanup_skipped_reason']!='serial_disconnected': raise ValueError('Invalid cleanup skip')
    if v.get('cleanup_replies_ok',0)>v.get('cleanup_replies_total',6): raise ValueError('Inconsistent cleanup counts')
    if v.get('cleanup_confirmed') is True and (v.get('serial_closed') is not True or v.get('cleanup_replies_total',0)==0 or v.get('cleanup_replies_ok')!=v.get('cleanup_replies_total')): raise ValueError('Unconfirmed native cleanup')

def validate_mdi_outcome(v):
    keys={'schema','stage','failure_category','native_launched','discovery_elapsed_ms','child_exit_code','transport_cleanup_ok','management_reason','management_acknowledged','pdu_version'}
    if not isinstance(v,dict) or set(v)-keys or type(v.get('schema')) is not int or v['schema']!=1 or not isinstance(v.get('stage'),str) or v['stage'] not in MDI_STAGES or not isinstance(v.get('failure_category'),str) or v['failure_category'] not in MDI_CATEGORIES:
        raise ValueError('Invalid MDI outcome')
    for k in ('native_launched','transport_cleanup_ok','management_acknowledged'):
        if k in v and type(v[k]) is not bool: raise ValueError('Invalid MDI outcome boolean')
    for k,limit in (('discovery_elapsed_ms',60000),('child_exit_code',255)):
        if k in v and (type(v[k]) is not int or not 0<=v[k]<=limit): raise ValueError('Invalid MDI outcome number')
    if 'management_reason' in v and (not isinstance(v['management_reason'],str) or v['management_reason'] not in MDI_MANAGEMENT_REASONS):
        raise ValueError('Invalid MDI management reason')
    if 'pdu_version' in v and (not isinstance(v['pdu_version'],str) or not re.fullmatch(r'[0-9]{1,3}(?:\.[0-9]{1,3}){1,3}',v['pdu_version'])):
        raise ValueError('Invalid MDI PDU version')

# Bounded offline-emulation evidence v1; labels only, never source reasons or screens.
FIELDS.update("""emulation_evidence emulation_context schema candi attempted completed cycles
serial_rx_bytes serial_rx_breaks serial_tx_bytes adapter_tx_confirmations native_uart external_tx
access address width profile engine_sha256 firmware_sha256 eprom.bin opsys.dwn candi.bin card.bin instruction_limit
deadline_ms session_end guest_crash input_count frame_count last_input_elapsed_ms last_frame_elapsed_ms
forced_stop submitter_notes_provided retained_sample_count samples_truncated max_frame_age_ms min_ram_available_kib""".split())
STOP_CODES = {'output_failure','adapter_failure','candi_stopped','instruction_budget','operator_or_deadline','operator_stop','guest_bootstrap_failure','guest_cpu_fault','link_unavailable','completed','unknown'}
SCREEN_STAGES = {'link_unavailable','firmware_missing','vehicle_link_wait','main_menu','model_year','dtc_menu','diagnostics_menu','other_unknown'}
CANDI_REASONS = {'unsupported_access','cpu_fault','instruction_budget','host_cancelled','none','unknown'}
EMULATION_PROFILES = {'offline_research', 'offline_native', 'mxp_research', 'mxp_native_read', 'mxp_clear_dtc', 'mxp_reset_counters', 'mxp_full_native', 'mxp_seeds'}
FIELDS.update({'deadline_enforced','blocked_request_sent'})
CANDI_NUMBERS = {'attempted','completed','cycles','pc','serial_rx_bytes','serial_rx_breaks','serial_tx_bytes','adapter_tx_confirmations','address','width'}
END_REASONS = {'unsupported_operation','background_stop','user_stop','normal_stop','startup_failure','host_deadline','forced_stop','process_exit','exited','adapter_stopped','wake_rejected','unsupported_command','app_quit'}
END_NUMBERS = {'elapsed_ms','input_count','frame_count','last_input_elapsed_ms','last_frame_elapsed_ms'}
def evidence_object(v, allowed, labels=None, numbers=(), booleans=()):
    if not isinstance(v, dict) or set(v) - set(allowed):
        raise ValueError('Unsupported emulation evidence fields')
    if v.get('unavailable') is True:
        if set(v) - {'unavailable','schema','session_id'}:
            raise ValueError('Invalid unavailable evidence')
    elif 'unavailable' in v:
        raise ValueError('Invalid unavailable evidence')
    for key, choices in (labels or {}).items():
        if key in v and (not isinstance(v[key],str) or v[key] not in choices):
            raise ValueError('Unsupported emulation evidence label')
    for key in numbers:
        if key in v and (type(v[key]) is not int or v[key] < 0):
            raise ValueError('Invalid emulation evidence number')
    for key in booleans:
        if key in v and type(v[key]) is not bool:
            raise ValueError('Invalid emulation evidence flag')

def validate_emulation(v):
    for key in ('submitter_notes_provided','samples_truncated','guest_crash'):
        if key in v and type(v[key]) is not bool:
            raise ValueError('Invalid report flag')
    if 'emulation_evidence' in v:
        e=v['emulation_evidence']
        evidence_object(e, {'schema','reason','stage','candi','unavailable'}, {'reason':STOP_CODES,'stage':SCREEN_STAGES})
        if not e.get('unavailable') and (type(e.get('schema')) is not int or e['schema'] != 1 or 'reason' not in e or 'stage' not in e):
            raise ValueError('Invalid emulation evidence schema')
        if 'candi' in e:
            evidence_object(e['candi'], CANDI_NUMBERS|{'reason','native_uart','external_tx','access'}, {'reason':CANDI_REASONS,'access':{'read','write'}}, CANDI_NUMBERS, {'native_uart','external_tx'})
    if 'emulation_context' in v:
        e=v['emulation_context']
        evidence_object(e, {'schema','session_id','profile','started_utc','engine_sha256','firmware_sha256','instruction_limit','deadline_ms','deadline_enforced','unavailable'}, {'profile':EMULATION_PROFILES}, {'schema','instruction_limit','deadline_ms'})
        if not e.get('unavailable') and (e.get('schema') != 1 or e.get('profile') not in EMULATION_PROFILES):
            raise ValueError('Invalid emulation context schema')
        if 'deadline_enforced' in e and type(e['deadline_enforced']) is not bool:
            raise ValueError('Invalid deadline flag')
        if 'engine_sha256' in e and (not isinstance(e['engine_sha256'],str) or not re.fullmatch('[a-f0-9]{64}',e['engine_sha256'])):
            raise ValueError('Invalid executable fingerprint')
        if 'firmware_sha256' in e:
            hashes=e['firmware_sha256']
            if not isinstance(hashes,dict) or set(hashes)-{'eprom.bin','opsys.dwn','candi.bin','card.bin'} or any(not isinstance(h,str) or not re.fullmatch('[a-f0-9]{64}',h) for h in hashes.values()):
                raise ValueError('Invalid firmware fingerprints')
        if 'started_utc' in e:
            try:
                if datetime.datetime.fromisoformat(e['started_utc'].replace('Z','+00:00')).tzinfo is None: raise ValueError()
            except (ValueError,TypeError,AttributeError): raise ValueError('Invalid emulation timestamp')
    if 'session_end' in v:
        e=v['session_end']
        evidence_object(e, END_NUMBERS|{'reason','exit_code','forced_stop','blocked_request_sent','unavailable'}, {'reason':END_REASONS}, END_NUMBERS, {'forced_stop'})
        if 'blocked_request_sent' in e and (e.get('reason') != 'unsupported_operation' or e['blocked_request_sent'] is not False):
            raise ValueError('Invalid blocked request evidence')
        if 'exit_code' in e and type(e['exit_code']) is not int: raise ValueError('Invalid process exit code')


# Cross-platform diagnostic evidence v2. No raw strings or memory payloads.
FIELDS.update("diagnostic_evidence artifacts terminal_fault recent_pcs session_mode last_operation primary_reason cleanup child_exit_code forced_termination usb_release protocol_cleanup startup_result startup_complete query_record_verified installed_record_verified channel_cleanup usb_closed fresh_dh_exchanges vehicle_tx host_transport report.json crash.json session-end.json host-performance.json connection-evidence.json cleanup-evidence.json result.json host-release.json".split())
EVIDENCE_ARTIFACTS={'report.json','crash.json','session-end.json','host-performance.json','connection-evidence.json','cleanup-evidence.json','result.json','host-release.json'}
EVIDENCE_ADAPTERS={'chipsoft','nano','mdi','mongoose','obdlink','vlinker','offline','unknown'}
HOST_TRANSPORT_TIMING_KEYS={'connect_started_elapsed_ms','prior_confirmed_release_elapsed_ms','release_to_connect_ms','first_probe_write_elapsed_ms','first_vehicle_write_elapsed_ms','confirmed_release_elapsed_ms'}
def validate_host_transport(t):
    allowed={'bluetooth_release','protocol_cleanup','child_exit_code','process_dead','forced_termination','security_transport_retained','workflow_qualified','timing'}
    if not isinstance(t,dict) or set(t)-allowed:
        raise ValueError('Invalid host transport evidence')
    if 'bluetooth_release' in t and t['bluetooth_release'] not in ('succeeded','failed','unknown','retained_for_security'):
        raise ValueError('Invalid bluetooth release status')
    if 'protocol_cleanup' in t and t['protocol_cleanup'] not in ('succeeded','failed','unknown'):
        raise ValueError('Invalid host transport cleanup status')
    if 'child_exit_code' in t and (type(t['child_exit_code']) is not int or not -2147483648<=t['child_exit_code']<=2147483647):
        raise ValueError('Invalid host transport exit code')
    for k in ('process_dead','forced_termination','security_transport_retained','workflow_qualified'):
        if k in t and type(t[k]) is not bool:
            raise ValueError('Invalid host transport boolean')
    if 'timing' in t:
        tm=t['timing']
        if not isinstance(tm,dict) or set(tm)-(HOST_TRANSPORT_TIMING_KEYS|{'clock'}):
            raise ValueError('Invalid host transport timing')
        if 'clock' in tm and tm['clock']!='android_elapsed_realtime':
            raise ValueError('Invalid host transport clock')
        for k in HOST_TRANSPORT_TIMING_KEYS & tm.keys():
            if tm[k] is not None and (type(tm[k]) is not int or not 0<=tm[k]<=2**53):
                raise ValueError('Invalid host transport timing value')

def validate_diagnostic(e):
    if not isinstance(e,dict) or set(e)-{'schema','adapter','artifacts','attempt_id','session_mode','last_operation','primary_reason','cleanup','terminal_fault','startup_result','host_transport'} or type(e.get('schema')) is not int or e['schema']!=2 or e.get('adapter') not in EVIDENCE_ADAPTERS:
        raise ValueError('Invalid diagnostic evidence')
    artifacts=e.get('artifacts')
    if not isinstance(artifacts,dict) or set(artifacts)-EVIDENCE_ARTIFACTS or any(v not in ('available','missing','unreadable','oversize','invalid') for v in artifacts.values()):raise ValueError('Invalid artifact availability')
    if 'attempt_id' in e and (not isinstance(e['attempt_id'],str) or not re.fullmatch(r'[a-f0-9]{8}-(?:[a-f0-9]{4}-){3}[a-f0-9]{12}',e['attempt_id'])):raise ValueError('Invalid diagnostic attempt')
    for key,allowed in {'session_mode':{'offline','read_only','full_native','security_seeds','unknown'},'last_operation':{'connection','vin','dtc_read','dtc_clear','ecu_info','engine_data','security','original_menus','manual_input','unknown'},'primary_reason':{'NONE','NO_ADAPTER','MULTIPLE_ADAPTERS','PERMISSION_DENIED','DISCONNECTED','TIMEOUT','IO_ERROR','PROTOCOL_OR_PROCESS_ERROR','VIN_UNAVAILABLE','CLEANUP_FAILED','USER_STOP','SETUP_REQUIRED'}}.items():
        if key in e and (not isinstance(e[key],str) or e[key] not in allowed):raise ValueError('Invalid diagnostic label')
    if 'host_transport' in e: validate_host_transport(e['host_transport'])
    if 'terminal_fault' in e:
        f=e['terminal_fault']
        if not isinstance(f,dict) or set(f)-{'pc','recent_pcs'}:raise ValueError('Invalid fault evidence')
        pcs=f.get('recent_pcs',[])
        if not isinstance(pcs,list) or len(pcs)>32 or any(type(v) is not int or not 0<=v<=4294967295 for v in pcs):raise ValueError('Invalid execution history')
        if 'pc' in f and f['pc'] is not None and (type(f['pc']) is not int or not 0<=f['pc']<=4294967295):raise ValueError('Invalid fault address')
    if 'cleanup' in e:
        c=e['cleanup']
        if not isinstance(c,dict) or set(c)-{'child_exit_code','forced_termination','usb_release','protocol_cleanup'}:raise ValueError('Invalid cleanup evidence')
        if 'child_exit_code' in c and (type(c['child_exit_code']) is not int or not -2147483648<=c['child_exit_code']<=2147483647):raise ValueError('Invalid child exit')
        if 'forced_termination' in c and type(c['forced_termination']) is not bool:raise ValueError('Invalid forced termination')
        for k in ('usb_release','protocol_cleanup'):
            if k in c and c[k] not in ('succeeded','failed','unknown','not_attempted'):raise ValueError('Invalid cleanup status')
    if 'startup_result' in e:
        r=e['startup_result'];flags={'startup_complete','query_record_verified','installed_record_verified','channel_cleanup','usb_closed'};nums={'fresh_dh_exchanges','vehicle_tx'}
        if not isinstance(r,dict) or set(r)-flags-nums:raise ValueError('Invalid startup result')
        if any(type(r[k]) is not bool for k in flags&r.keys()) or any(type(r[k]) is not int or r[k]<0 for k in nums&r.keys()):raise ValueError('Invalid startup values')

# Build/program identity, schema 1. Three separate axes, never merged:
#   program_identity  the native engine that ran a session (written when the session is created)
#   shell_identity    the app that launched that session (written before the engine starts)
#   preparer_identity the app that froze this report for review
# Send-time uploader identity is NOT part of the report body: it arrives in a header and is
# stored in a separate submission-event object, so the frozen bytes and receipt never change.
# Every identity here is a client claim until its executable/package hash matches a trusted manifest.
#   firmware_identity the diagnostic card/boot/opsys/CANdi images and adapter firmware a session
#                     actually loaded (hashes of loaded bytes, never a selected UI label)
IDENTITY_CONTAINERS = {'program_identity', 'shell_identity', 'preparer_identity', 'firmware_identity'}
IDENTITY_ONLY = set('''identity_schema name architecture source_revision source_dirty channel build_epoch
executable_sha256 executable_present package package_sha256 recorded_by engine_version
card_sha256 eprom_sha256 opsys_sha256 candi_sha256 card_id card_bytes adapter_kind adapter_firmware
adapter_hardware'''.split())
FIRMWARE_HASHES = ('card_sha256', 'eprom_sha256', 'opsys_sha256', 'candi_sha256')
FIELDS.update(IDENTITY_CONTAINERS | IDENTITY_ONLY)
IDENTITY_ARCHES = {'arm64', 'x86_64', 'arm', 'armv7', 'x86', 'unknown'}
IDENTITY_CHANNELS = {'release', 'preview', 'dev', 'unknown'}
IDENTITY_RECORDERS = {'core', 'shell_prelaunch', 'shell'}
IDENTITY_PLATFORMS = {'android', 'macos', 'windows', 'linux', 'ios'}
IDENTITY_PACKAGES = set(ANDROID_APPS) | {DESKTOP_APP, IOS_APP}
# Digit-led release versions (0.1-dev, 0.1.0-preview.90, 0.2.25-recovered-core.4) or explicit placeholders.
_VERSION_RE = re.compile(r'(?=.{1,64}$)(?:\d{1,3}(?:\.\d{1,3}){1,3}(?:[-+][0-9A-Za-z]+(?:[.-][0-9A-Za-z]+)*)?|development|unknown)')
_CARD_ID_RE = re.compile(r'[A-Za-z0-9][A-Za-z0-9._-]{0,79}')
FIRMWARE_ROLES = {'card_sha256': 'card', 'eprom_sha256': 'eprom', 'opsys_sha256': 'opsys', 'candi_sha256': 'candi'}
_NAME_RE = re.compile(r'[A-Za-z0-9][A-Za-z0-9 ._()-]{0,63}')
_REVISION_RE = re.compile(r'[a-f0-9]{40}|unknown')
_SHA256_RE = re.compile(r'[a-f0-9]{64}')
UPLOADER_HEADER = 'X-OpenSAAB-Uploader'
UPLOADER_MAX_BYTES = 1024

def _identity_common(v, allowed, required):
    if not isinstance(v, dict) or set(v) - allowed or not required <= set(v):
        raise ValueError('Invalid build identity')
    if v.get('identity_schema') != 1 or type(v['identity_schema']) is not int:
        raise ValueError('Invalid build identity schema')
    if not isinstance(v.get('version'), str) or not _VERSION_RE.fullmatch(v['version']):
        raise ValueError('Invalid build version')
    if not isinstance(v.get('source_revision'), str) or not _REVISION_RE.fullmatch(v['source_revision']):
        raise ValueError('Invalid source revision')
    if v.get('channel') not in IDENTITY_CHANNELS:
        raise ValueError('Invalid build channel')
    for key in ('source_dirty', 'executable_present'):
        if key in v and type(v[key]) is not bool:
            raise ValueError('Invalid build identity flag')
    for key in ('build_epoch', 'version_code'):
        if key in v and (type(v[key]) is not int or not 0 <= v[key] <= 2**53):
            raise ValueError('Invalid build identity number')
    for key in ('executable_sha256', 'package_sha256'):
        if key in v and (not isinstance(v[key], str) or not _SHA256_RE.fullmatch(v[key])):
            raise ValueError('Invalid build fingerprint')
    if 'architecture' in v and v['architecture'] not in IDENTITY_ARCHES:
        raise ValueError('Invalid build architecture')
    if 'recorded_by' in v and v['recorded_by'] not in IDENTITY_RECORDERS:
        raise ValueError('Invalid identity recorder')
    if 'platform' in v and v['platform'] not in IDENTITY_PLATFORMS:
        raise ValueError('Invalid identity platform')

def validate_program_identity(v):
    """Engine identity. Accepts the existing canonical 3-field form (legacy, unverifiable) or schema 1."""
    if isinstance(v, dict) and 'identity_schema' not in v:
        if (set(v) - {'name', 'version', 'architecture'} or not isinstance(v.get('version'), str)
                or not _VERSION_RE.fullmatch(v['version'])
                or ('name' in v and (not isinstance(v['name'], str) or not _NAME_RE.fullmatch(v['name'])))
                or ('architecture' in v and v['architecture'] not in IDENTITY_ARCHES)):
            raise ValueError('Invalid legacy program identity')
        return
    _identity_common(v, {'identity_schema', 'name', 'version', 'architecture', 'source_revision', 'source_dirty',
                         'channel', 'build_epoch', 'executable_sha256', 'executable_present', 'recorded_by'},
                     {'identity_schema', 'name', 'version', 'architecture', 'source_revision', 'channel'})
    if not isinstance(v['name'], str) or not _NAME_RE.fullmatch(v['name']):
        raise ValueError('Invalid program name')
    if v.get('executable_present') is False and 'executable_sha256' in v:
        raise ValueError('Missing executable cannot have a fingerprint')

def validate_app_identity(v):
    """Shell or preparer identity: the installed app package, not the engine crate version."""
    _identity_common(v, {'identity_schema', 'package', 'version', 'version_code', 'source_revision', 'source_dirty',
                         'channel', 'build_epoch', 'package_sha256', 'architecture', 'platform', 'recorded_by',
                         'executable_sha256', 'executable_present', 'engine_version'},
                     {'identity_schema', 'package', 'version', 'source_revision', 'channel'})
    if v['package'] not in IDENTITY_PACKAGES:
        raise ValueError('Invalid app package')
    if v.get('executable_present') is False and 'executable_sha256' in v:
        raise ValueError('Missing executable cannot have a fingerprint')
    if 'engine_version' in v and (not isinstance(v['engine_version'], str) or not _VERSION_RE.fullmatch(v['engine_version'])):
        raise ValueError('Invalid engine version')

def validate_firmware_identity(v):
    """Images and adapter firmware actually loaded for a session; hashes are of loaded bytes."""
    allowed = {'identity_schema', 'recorded_by', 'card_id', 'card_bytes', 'adapter_kind', 'adapter_firmware',
               'adapter_hardware', *FIRMWARE_HASHES}
    if not isinstance(v, dict) or set(v) - allowed or v.get('identity_schema') != 1 or type(v['identity_schema']) is not int:
        raise ValueError('Invalid firmware identity')
    for key in FIRMWARE_HASHES:
        if key in v and (not isinstance(v[key], str) or not _SHA256_RE.fullmatch(v[key])):
            raise ValueError('Invalid firmware fingerprint')
    if 'card_id' in v and (not isinstance(v['card_id'], str) or not _CARD_ID_RE.fullmatch(v['card_id'])):
        raise ValueError('Invalid card identifier')
    if 'card_bytes' in v and (type(v['card_bytes']) is not int or not 0 < v['card_bytes'] <= 2**31):
        raise ValueError('Invalid card size')
    if 'adapter_kind' in v and v['adapter_kind'] not in EVIDENCE_ADAPTERS:
        raise ValueError('Invalid adapter kind')
    if 'adapter_firmware' in v and (not isinstance(v['adapter_firmware'], str) or
            not re.fullmatch(r'[0-9]{1,3}(?:\.[0-9]{1,3}){1,3}(?:[-+][A-Za-z0-9._-]{1,20})?', v['adapter_firmware'])):
        raise ValueError('Invalid adapter firmware')
    if 'adapter_hardware' in v and (not isinstance(v['adapter_hardware'], str) or
            not re.fullmatch(r'[A-Za-z0-9][A-Za-z0-9 ._-]{0,31}', v['adapter_hardware'])):
        raise ValueError('Invalid adapter hardware')
    if 'recorded_by' in v and v['recorded_by'] not in IDENTITY_RECORDERS:
        raise ValueError('Invalid identity recorder')

IDENTITY_VALIDATORS = {'program_identity': validate_program_identity, 'shell_identity': validate_app_identity,
                       'preparer_identity': validate_app_identity, 'firmware_identity': validate_firmware_identity}

def require_identity(report):
    """Report format 2 must identify its preparer and how every session was launched.

    program_identity stays optional per session (the engine may never have started), but when
    present it must be schema 1. Format 1 keeps today's rules exactly.
    """
    p = report.get('preparer_identity')
    if not isinstance(p, dict) or p.get('identity_schema') != 1:
        raise ValueError('Report identity is required')
    sessions = report.get('recent_sessions', [])
    if not isinstance(sessions, list):
        raise ValueError('Report identity is required')
    for s in sessions:
        if not isinstance(s, dict) or not isinstance(s.get('shell_identity'), dict):
            raise ValueError('Session identity is required')
        program = s.get('program_identity')
        if program is not None and program.get('identity_schema') != 1:
            raise ValueError('Session identity is required')

def parse_uploader(raw):
    """Send-time uploader claim from a header. Returns (status, identity); never raises."""
    if raw is None:
        return 'absent', None
    try:
        if len(raw.encode('utf-8')) > UPLOADER_MAX_BYTES:
            raise ValueError('oversize')
        value = json.loads(raw)
        validate_app_identity(value)
        return 'present', value
    except (ValueError, TypeError, AttributeError, RecursionError):
        return 'invalid', None

def validate(value, depth=0):
    if depth > 8:
        raise ValueError('Report is too deeply nested')
    if isinstance(value, dict):
        if 'usb_tracking' in value:validate_usb_tracking(value['usb_tracking'])
        validate_emulation(value)
        if "native_cleanup" in value: validate_native_cleanup(value["native_cleanup"])
        if "mdi_outcome" in value: validate_mdi_outcome(value["mdi_outcome"])
        if "diagnostic_evidence" in value: validate_diagnostic(value["diagnostic_evidence"])
        if len(value) > 48 or any(k not in FIELDS for k in value):
            raise ValueError('Unsupported report fields')
        # Identity-only keys are accepted solely inside identity objects, never as free fields.
        if IDENTITY_ONLY & value.keys():
            raise ValueError('Unsupported report fields')
        for key in IDENTITY_CONTAINERS & value.keys():
            IDENTITY_VALIDATORS[key](value[key])
        if 'failure_stage' in value and (not isinstance(value['failure_stage'],str) or value['failure_stage'] not in IOS_FAILURE_STAGES):
            raise ValueError('Unsupported failure stage')
        if 'model' in value and (not isinstance(value['model'], str) or not re.fullmatch(r'[A-Za-z0-9,._-]{1,40}',value['model'])):
            raise ValueError('Unsupported device model')
        if 'security_status' in value:
            auth = value['security_status']
            if (not isinstance(auth, dict) or set(auth) - {'auth_status', 'freshness', 'observed_utc', 'status_utc', 'vehicle_access_verified'}
                    or auth.get('auth_status') not in ('[INIT_AUTH]', '[PRE-AUTH]', '[POST-AUTH]', '[INVALID]', '[N/A]')
                    or auth.get('freshness') not in ('Fresh', 'Stale', 'Age unknown')
                    or auth.get('vehicle_access_verified') is not False or 'observed_utc' not in auth):
                raise ValueError('Invalid security status snapshot')
            for key in ('observed_utc', 'status_utc'):
                if key in auth:
                    stamp = auth[key]
                    if not isinstance(stamp, str) or len(stamp) > 40:
                        raise ValueError('Invalid status timestamp')
                    try:
                        parsed = datetime.datetime.fromisoformat(stamp.replace('Z', '+00:00'))
                        if parsed.tzinfo is None:
                            raise ValueError('Timezone required')
                    except (ValueError, TypeError):
                        raise ValueError('Invalid status timestamp')
        if 'firmware_version' in value and (not isinstance(value['firmware_version'], str) or
                not re.fullmatch(r'[0-9]{1,3}(?:\.[0-9]{1,3}){1,3}(?:[-+][A-Za-z0-9._-]{1,20})?', value['firmware_version'])):
            raise ValueError('Unsupported firmware version')
        for key, allowed in (('event', DIAGNOSTIC_EVENTS), ('category', FAILURE_CATEGORIES),
                             ('failure_category', FAILURE_CATEGORIES),
                             ('incident_relation', {'unknown', 'same_session', 'different_session'})):
            if key in value and (not isinstance(value[key], str) or value[key] not in allowed):
                raise ValueError('Unsupported diagnostic label')
        if 'session_id' in value and (not isinstance(value['session_id'], str) or
                not re.fullmatch(r'(?:[a-f0-9]{64}|(?:chipsoft|native|offline|mdi|mongoose)-[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12})', value['session_id'])):
            raise ValueError('Unsupported session identifier')
        for key, limit in (('diagnostic_events', 32), ('failure_categories', 16)):
            if key in value and (not isinstance(value[key], list) or len(value[key]) > limit):
                raise ValueError('Too many diagnostic entries')
        if 'panic_location' in value:
            validate_panic_location(value['panic_location'])
        for key, child in value.items():
            # Identity containers and strictly validated objects are checked above.
            if key not in IDENTITY_CONTAINERS and key not in ('panic_location','mdi_outcome','native_cleanup','host_transport','usb_tracking'):
                validate(child, depth + 1)
    elif isinstance(value, list):
        if len(value) > 40:
            raise ValueError('Too many report entries')
        for child in value:
            validate(child, depth + 1)
    elif isinstance(value, str):
        if len(value) > 2048:
            raise ValueError('Report text is too long')
    elif value is not None and not isinstance(value, (bool, int)):
        raise ValueError('Unsupported report value')

def parse_report(body):
    if not body or len(body) > MAX_BYTES:
        raise ValueError('Report size is invalid')
    report = json.loads(body.decode('utf-8'))
    validate(report)
    if not isinstance(report, dict):
        raise ValueError('Unsupported report format')
    if type(report.get('format')) is int and report['format'] == 2:
        require_identity(report)  # identity is enforced for the new format only
    elif report.get('format') != 1:  # legacy acceptance kept exactly as deployed
        raise ValueError('Unsupported report format')
    app = report.get('app')
    if not isinstance(report.get('description'), str):
        raise ValueError('Required report information is missing')
    if app in ANDROID_APPS:
        if not isinstance(report.get('android_api'), int):
            raise ValueError('Required report information is missing')
    elif app == IOS_APP:
        if report.get('platform') != 'ios' or report.get('arch') != 'arm64' or 'android_api' in report:
            raise ValueError('Required iOS report information is missing')
    elif app == DESKTOP_APP:
        if report.get('platform') not in ('macos', 'windows', 'linux') or report.get('arch') not in ('arm64', 'x86_64'):
            raise ValueError('Required report information is missing')
        if 'android_api' in report:
            raise ValueError('Unsupported report fields')
    else:
        raise ValueError('Unsupported application')
    return json.dumps(report, ensure_ascii=True, sort_keys=True, separators=(',', ':')).encode()

REPORT_PREFIX = 'support-reports/v1/'
PROBE_PREFIX = 'support-probes/v1/'
REJECTION_PREFIX = 'metrics/support-rejections/v1/'
INDEX_PREFIX = 'support-index/v1/'
SUBMISSION_PREFIX = 'support-submissions/v1/'
VIDEO_PREFIX = 'support-videos/v1/'
VIDEO_ARCHIVE_PREFIX = 'support-videos-archive/v1/'
VIDEO_INDEX_PREFIX = 'support-videos-index/v1/'
MANIFEST_KEY = 'support-manifests/v1/trusted.json'
VIDEO_MAX_BYTES = 25 * 1024 * 1024
VIDEO_WINDOW_SECONDS = 86400
VIDEO_RETENTION_DAYS = 30
VIDEO_RETENTION_HEADER = 'X-OpenSAAB-Retention'
VIDEO_RETENTION_DEFAULT = '30-days'
VIDEO_RETENTION_ARCHIVE = 'archive-opt-in'
VIDEO_BRANDS = frozenset({b'isom', b'iso2', b'mp41', b'mp42', b'avc1', b'M4V '})

def _is_missing_object(exc):
    if isinstance(exc, KeyError):
        return True
    resp = getattr(exc, 'response', None)
    if isinstance(resp, dict):
        code = str(resp.get('Error', {}).get('Code', ''))
        status = resp.get('ResponseMetadata', {}).get('HTTPStatusCode')
        if status == 404 or code in ('404', 'NoSuchKey', 'NotFound'):
            return True
    return False

def _is_precondition_failed(exc):
    if isinstance(exc, FileExistsError):
        return True
    resp = getattr(exc, 'response', None)
    if isinstance(resp, dict):
        code = str(resp.get('Error', {}).get('Code', ''))
        status = resp.get('ResponseMetadata', {}).get('HTTPStatusCode')
        if status == 412 or code in ('412', 'PreconditionFailed'):
            return True
    return False

def _valid_mp4_header(header):
    return len(header) >= 12 and header[4:8] == b'ftyp' and bytes(header[8:12]) in VIDEO_BRANDS

def _utc_now():
    return datetime.datetime.now(datetime.timezone.utc).strftime('%Y-%m-%dT%H:%M:%S.%fZ')

def load_manifest(raw):
    """Trusted release manifest -> {sha256: entry}. Written only by release tooling, never by clients.

    {"schema":1,"entries":[
      {"sha256":"<64 hex>","kind":"executable"|"package","version":"<release version>","source_revision":"<40 hex>"},
      {"sha256":"<64 hex>","kind":"firmware","role":"card"|"eprom"|"opsys"|"candi","version":"<catalog id>",
       "source_revision":"unknown","aliases":["<other catalog id for identical bytes>", ...]}, ...]}

    Firmware entries bind image bytes to an image role and a catalog id; identical bytes legitimately
    published under several catalog ids must be listed explicitly as aliases. Any malformed or
    contradictory entry invalidates the whole manifest (fail closed: nothing verifies).
    """
    doc = json.loads(raw)
    if not isinstance(doc, dict) or doc.get('schema') != 1 or not isinstance(doc.get('entries'), list):
        raise ValueError('Invalid manifest')
    out = {}
    for e in doc['entries']:
        if (not isinstance(e, dict) or e.get('kind') not in ('executable', 'package', 'firmware')
                or not isinstance(e.get('sha256'), str) or not _SHA256_RE.fullmatch(e['sha256'])
                or not isinstance(e.get('source_revision'), str) or not _REVISION_RE.fullmatch(e['source_revision'])):
            raise ValueError('Invalid manifest entry')
        if e['kind'] == 'firmware':
            aliases = e.get('aliases', [])
            if (set(e) - {'sha256', 'kind', 'role', 'version', 'source_revision', 'aliases'}
                    or e.get('role') not in FIRMWARE_ROLES.values()
                    or not isinstance(e.get('version'), str) or not _CARD_ID_RE.fullmatch(e['version'])
                    or not isinstance(aliases, list) or len(aliases) > 16
                    or any(not isinstance(a, str) or not _CARD_ID_RE.fullmatch(a) for a in aliases)):
                raise ValueError('Invalid firmware manifest entry')
            entry = {'kind': 'firmware', 'role': e['role'], 'version': e['version'],
                     'source_revision': e['source_revision'], 'aliases': sorted(set(aliases))}
        else:
            if (set(e) - {'sha256', 'kind', 'version', 'source_revision'}
                    or not isinstance(e.get('version'), str) or not _VERSION_RE.fullmatch(e['version'])):
                raise ValueError('Invalid manifest entry')
            entry = {k: e[k] for k in ('kind', 'version', 'source_revision')}
        if e['sha256'] in out and out[e['sha256']] != entry:
            raise ValueError('Contradictory manifest entries')
        out[e['sha256']] = entry
    return out

def _manifest_match(manifest, digest, kind, version=None, revision=None):
    entry = manifest.get(digest)
    if entry is None:
        return 'unverified_claim'
    if entry['kind'] != kind or (version is not None and
                                 (entry['version'] != version or entry['source_revision'] != revision)):
        return 'manifest_mismatch'
    return 'verified'

def verify_identity(claim, manifest, role):
    """Well-formed is not authentic: only a manifest hash match with agreeing version/revision verifies.

    role 'program': the engine's own executable hash vs. the engine version.
    role 'app':     the installed package hash vs. the app version (never the engine crate version).
    """
    if claim is None:
        return 'absent'
    if not isinstance(claim, dict) or claim.get('identity_schema') != 1:
        return 'legacy_claim'
    if role == 'program':
        if claim.get('executable_present') is False:
            return 'executable_missing'
        digest, kind = claim.get('executable_sha256'), 'executable'
    else:
        digest, kind = claim.get('package_sha256'), 'package'
    if not digest:
        return 'unverified_claim'
    return _manifest_match(manifest, digest, kind, claim['version'], claim['source_revision'])

def verify_launch(claim, manifest):
    """Which engine binary an app found immediately before launching it (shell pre-launch record)."""
    if not isinstance(claim, dict) or claim.get('identity_schema') != 1:
        return 'absent'
    if claim.get('executable_present') is False:
        return 'executable_missing'
    digest = claim.get('executable_sha256')
    if not digest:
        return 'absent'
    result = _manifest_match(manifest, digest, 'executable')
    if result == 'verified' and 'engine_version' in claim and manifest[digest]['version'] != claim['engine_version']:
        return 'manifest_mismatch'
    return result

def verify_firmware(claim, manifest):
    """Per-image verification: each hash must be a trusted image in the SAME role, and the card image
    must match the claimed card id (or an explicit manifest alias). Adapter firmware is reported only.

    Returns {'verification', 'images': {role: result}, 'catalog_card_id'}.
    """
    if claim is None:
        return {'verification': 'absent', 'images': {}, 'catalog_card_id': None}
    images, catalog_card_id = {}, None
    for key, role in FIRMWARE_ROLES.items():
        digest = claim.get(key)
        if not digest:
            continue
        entry = manifest.get(digest)
        if entry is None:
            images[role] = 'unverified_claim'
        elif entry['kind'] != 'firmware' or entry['role'] != role:
            images[role] = 'manifest_mismatch'
        elif role == 'card' and 'card_id' in claim and claim['card_id'] not in {entry['version'], *entry['aliases']}:
            images[role] = 'manifest_mismatch'  # trusted bytes, but not the card the session claims it loaded
        else:
            images[role] = 'verified'
            if role == 'card':
                catalog_card_id = entry['version']
    results = set(images.values())
    overall = ('unverified_claim' if not images else 'manifest_mismatch' if 'manifest_mismatch' in results
               else 'unverified_claim' if 'unverified_claim' in results else 'verified')
    return {'verification': overall, 'images': images, 'catalog_card_id': catalog_card_id}

def launch_consistency(shell, program):
    """The core confirms the engine the shell recorded before launch."""
    pre = shell.get('executable_sha256') if isinstance(shell, dict) else None
    own = program.get('executable_sha256') if isinstance(program, dict) else None
    if not pre or not own:
        return 'unconfirmed'
    return 'consistent' if pre == own else 'mismatch'

def _claim(v):
    return v if isinstance(v, dict) else None

def build_index(report_id, report, manifest, manifest_status='loaded'):
    """Derived, recomputable identity summary. Never alters the stored report body or its receipt."""
    sessions = []
    rows = report.get('recent_sessions') if isinstance(report.get('recent_sessions'), list) else []
    for i, s in enumerate(rows):
        if not isinstance(s, dict):
            continue
        program, shell = _claim(s.get('program_identity')), _claim(s.get('shell_identity'))
        firmware = _claim(s.get('firmware_identity'))
        sessions.append({'index': i,
                         'session_id': s.get('session_id') if isinstance(s.get('session_id'), str) else None,
                         'program': {'claim': program, 'verification': verify_identity(program, manifest, 'program')},
                         'shell': {'claim': shell, 'verification': verify_identity(shell, manifest, 'app'),
                                   'launch_verification': verify_launch(shell, manifest)},
                         'firmware': {'claim': firmware, **verify_firmware(firmware, manifest)},
                         'launch_consistency': launch_consistency(shell, program)})
    top_program = _claim(report.get('program_identity'))
    preparer = _claim(report.get('preparer_identity'))
    schema1 = [c for c in [preparer, top_program] + [x['claim'] for s in sessions for x in (s['program'], s['shell'])]
               if c is not None and c.get('identity_schema') == 1]
    def v1(c):
        return isinstance(c, dict) and c.get('identity_schema') == 1
    # Complete: preparer known, every session's launch recorded, and the engine either confirmed
    # its own identity or the shell recorded that the engine executable was missing.
    complete = v1(preparer) and all(
        v1(s['shell']['claim']) and (v1(s['program']['claim']) or s['shell']['claim'].get('executable_present') is False)
        for s in sessions)
    classification = 'identity_v1' if complete else ('partial_identity' if schema1 else 'legacy_unverified')
    return {'schema': 1, 'report_id': report_id, 'indexed_utc': _utc_now(), 'classification': classification,
            'manifest_status': manifest_status, 'manifest_entries': len(manifest),
            'report_app': report.get('app') if isinstance(report.get('app'), str) else None,
            'report_version': report.get('version') if isinstance(report.get('version'), str) else None,
            'report_format': report.get('format') if type(report.get('format')) is int else None,
            'preparer': {'claim': preparer, 'verification': verify_identity(preparer, manifest, 'app'),
                         'engine_verification': verify_launch(preparer, manifest)},
            'program': {'claim': top_program, 'verification': verify_identity(top_program, manifest, 'program')}
                       if top_program is not None else None,
            'sessions': sessions}

def _put_json(client, bucket_name, key, doc, if_none_match=None):
    body = json.dumps(doc, ensure_ascii=True, sort_keys=True, separators=(',', ':')).encode()
    kwargs = {'Bucket': bucket_name, 'Key': key, 'Body': body, 'ContentType': 'application/json',
              'Metadata': {'sha256': hashlib.sha256(body).hexdigest()}}
    if if_none_match is not None:
        kwargs['IfNoneMatch'] = if_none_match
    client.put_object(**kwargs)

class Limits:
    def __init__(self, per_client=10, total_limit=100):
        self.lock = threading.Lock()
        self.clients = {}
        self.total = deque()
        self.per_client = per_client
        self.total_limit = total_limit
    def accept(self, address):
        now = time.monotonic()
        with self.lock:
            while self.total and self.total[0] < now - 3600:
                self.total.popleft()
            self.clients = {k: v for k, v in self.clients.items() if v and v[-1] >= now - 3600}
            q = self.clients.setdefault(address, deque())
            while q and q[0] < now - 3600:
                q.popleft()
            if len(q) >= self.per_client or len(self.total) >= self.total_limit:
                raise HTTPException(429, 'Please try sending later', headers={'Retry-After': '3600'})
            q.append(now)
            self.total.append(now)

def make_router(storage, bucket, admin_token, manifest_source=None, manifest_ttl=600.0):
    router = APIRouter()
    limits = Limits()
    probe_limits = Limits()
    video_limits = Limits(per_client=10, total_limit=30)
    cache = {'at': None, 'manifest': {}, 'status': 'unavailable'}
    cache_lock = threading.Lock()

    def configured():
        client = storage()
        if client is None or not bucket() or not admin_token():
            raise HTTPException(503, 'Report storage is temporarily unavailable')
        return client

    def manifest():
        """Trusted manifest, cached. Any failure degrades to 'unverified', never blocks an upload."""
        with cache_lock:
            now = time.monotonic()
            if cache['at'] is not None and now - cache['at'] < manifest_ttl:
                return cache['manifest'], cache['status']
            try:
                if manifest_source is not None:
                    raw = manifest_source()
                else:
                    raw = storage().get_object(Bucket=bucket(), Key=MANIFEST_KEY)['Body'].read(4 * 1024 * 1024)
                cache.update(manifest=load_manifest(raw), status='loaded')
            except Exception:
                cache.update(manifest={}, status='unavailable')
            cache['at'] = now
            return cache['manifest'], cache['status']

    def record_sidecars(client, report_id, body, uploader_status, uploader):
        """Best-effort, written only after the report body is confirmed. Body and receipt never change."""
        try:
            _put_json(client, bucket(), SUBMISSION_PREFIX + report_id + '/' + _utc_now() + '-' + secrets.token_hex(4) + '.json',
                      {'schema': 1, 'report_id': report_id, 'received_utc': _utc_now(),
                       'uploader_status': uploader_status, 'uploader': uploader})
        except Exception:
            pass
        try:
            trusted, status = manifest()
            _put_json(client, bucket(), INDEX_PREFIX + report_id + '.json',
                      build_index(report_id, json.loads(body), trusted, status))
        except Exception:
            pass

    def save(body, uploader_status='absent', uploader=None, probe=False):
        client = configured()
        digest = hashlib.sha256(body).hexdigest()
        report_id = 'OS-' + digest[:24]
        key = (PROBE_PREFIX if probe else REPORT_PREFIX) + report_id + '.json'
        # Content-addressed key: retrying the same frozen report keeps its number.
        try:
            client.put_object(Bucket=bucket(), Key=key, Body=body,
                              ContentType='application/json', Metadata={'sha256': digest})
            stored = client.head_object(Bucket=bucket(), Key=key)
            if stored.get('ContentLength') != len(body) or stored.get('Metadata', {}).get('sha256') != digest:
                raise RuntimeError('Storage verification failed')
        except Exception:
            raise HTTPException(503, 'Report was not confirmed; keep your local copy and retry') from None
        if not probe:
            record_sidecars(client, report_id, body, uploader_status, uploader)
        return {'report_id': report_id, 'stored': True}

    # Bounded per-minute counters: no body, body hash, IP, user agent, unknown
    # field names or exception text. Client claims are deliberately labelled.
    rejection_lock = threading.Lock()
    rejection_window = {'minute': '', 'counts': {}, 'instance': secrets.token_hex(8)}

    def record_rejection(reason, status, claimed=None):
        now = _utc_now()
        minute = now[:16]
        platform, version = 'unknown', 'unknown'
        if isinstance(claimed, dict):
            if claimed.get('app') in ANDROID_APPS:
                platform = 'android'
            elif claimed.get('app') == IOS_APP:
                platform = 'ios'
            elif claimed.get('app') == DESKTOP_APP and claimed.get('platform') in ('macos', 'windows', 'linux'):
                platform = claimed['platform']
            v = claimed.get('version')
            if isinstance(v, str) and re.fullmatch(r'[0-9]{1,3}\.[0-9]{1,3}\.[0-9]{1,3}(?:-(?:(?:preview|beta|headunit|ecm-preview|support)\.[0-9]{1,4}|dev\.[a-z0-9]{1,24}\.[0-9]{1,4}))?', v):
                version = v
        with rejection_lock:
            if rejection_window['minute'] != minute:
                rejection_window.update(minute=minute, counts={})
            counts = rejection_window['counts']
            key = (reason, status, platform, version)
            if key not in counts and len(counts) >= 64:
                key = (reason, status, 'unknown', 'unknown')
            counts[key] = min(counts.get(key, 0) + 1, 2**31-1)
            event = {'schema': 1, 'minute_utc': minute + ':00Z', 'updated_utc': now,
                     'counts': [{'reject_reason_code': k[0], 'http_status': k[1],
                                 'claimed_platform': k[2], 'claimed_app_version': k[3], 'count': n}
                                for k, n in sorted(counts.items())]}
            try:
                client = storage()
                if client is None or not bucket():
                    raise RuntimeError()
                _put_json(client, bucket(), REJECTION_PREFIX + minute.replace(':', '').replace('T', '/') +
                          '/' + rejection_window['instance'] + '.json', event)
            except Exception:
                # Safe fallback; telemetry never changes the original HTTP outcome.
                logging.getLogger(__name__).warning(json.dumps({'event': 'support_rejection_metric_unavailable',
                    'reject_reason_code': reason, 'http_status': status}))

    async def receive(request, probe=False):
        async def reject(reason, status, detail, claimed=None):
            if not probe:
                await run_in_threadpool(record_rejection, reason, status, claimed)
            raise HTTPException(status, detail)
        (probe_limits if probe else limits).accept(request.client.host if request.client else 'unknown')
        if request.headers.get('X-OpenSAAB-Consent') != 'support-report-v1':
            return await reject('missing_consent', 400, 'Review and confirm the report before sending')
        if request.headers.get('content-type', '').split(';')[0].strip() != 'application/json':
            return await reject('unsupported_media_type', 415, 'Expected a JSON report')
        body = bytearray()
        async for chunk in request.stream():
            body.extend(chunk)
            if len(body) > MAX_BYTES:
                return await reject('too_large', 413, 'Report is too large')
        try:
            clean = parse_report(bytes(body))
        except (ValueError, TypeError, RecursionError):
            claimed = None
            try:
                claimed = json.loads(body)
            except (ValueError, UnicodeError, RecursionError):
                pass
            return await reject('invalid_report', 400, 'Invalid support report', claimed)
        if len(clean) > MAX_BYTES:
            return await reject('too_large', 413, 'Report is too large')
        uploader_status, uploader = parse_uploader(request.headers.get(UPLOADER_HEADER))
        return await run_in_threadpool(save, clean, uploader_status, uploader, probe)

    @router.post('/api/support/reports', status_code=201)
    async def upload(request: Request):
        return await receive(request)

    def check_video_report(report_id):
        client = configured()
        report_key = REPORT_PREFIX + report_id + '.json'
        try:
            head = client.head_object(Bucket=bucket(), Key=report_key)
        except Exception as exc:
            if _is_missing_object(exc):
                raise HTTPException(404, 'Report not found') from None
            raise HTTPException(503, 'Report storage is temporarily unavailable') from None
        last_mod = head.get('LastModified')
        if not isinstance(last_mod, datetime.datetime):
            raise HTTPException(410, 'The 24-hour video upload window for this report has closed')
        if last_mod.tzinfo is None:
            last_mod = last_mod.replace(tzinfo=datetime.timezone.utc)
        origin_utc = last_mod
        try:
            raw = client.get_object(Bucket=bucket(), Key=report_key)['Body'].read(MAX_BYTES + 1)
            if len(raw) <= MAX_BYTES:
                created = json.loads(raw).get('created_utc')
                if isinstance(created, str) and len(created) <= 40:
                    parsed = datetime.datetime.fromisoformat(created.replace('Z', '+00:00'))
                    if parsed.tzinfo is not None and parsed < origin_utc:
                        origin_utc = parsed
        except Exception:
            pass
        age = (datetime.datetime.now(datetime.timezone.utc) - origin_utc).total_seconds()
        if age > VIDEO_WINDOW_SECONDS:
            raise HTTPException(410, 'The 24-hour video upload window for this report has closed')

    def save_video(report_id, digest, size, spool, archive_opt_in=False):
        client = configured()
        index_key = VIDEO_INDEX_PREFIX + report_id + '.json'
        try:
            existing = json.loads(client.get_object(Bucket=bucket(), Key=index_key)['Body'].read(MAX_BYTES + 1))
        except Exception as exc:
            if not _is_missing_object(exc):
                raise HTTPException(503, 'Video storage was not confirmed; keep your local copy and retry') from None
            existing = None
        if isinstance(existing, dict):
            if existing.get('sha256') == digest:
                existing_opt_in = bool(existing.get('archive_opt_in', False))
                return {
                    'stored': True,
                    'already_stored': True,
                    'report_id': report_id,
                    'video_id': existing['video_id'],
                    'size_bytes': existing['size_bytes'],
                    'retention_days': existing.get('retention_days', 0 if existing_opt_in else VIDEO_RETENTION_DAYS),
                    'retention_policy': existing.get('retention_policy', 'archive_opt_in' if existing_opt_in else '30_days'),
                    'archive_opt_in': existing_opt_in,
                }
            raise HTTPException(409, 'A video is already attached to this report')
        video_id = 'OSV-' + digest[:16]
        prefix = VIDEO_ARCHIVE_PREFIX if archive_opt_in else VIDEO_PREFIX
        retention_days = 0 if archive_opt_in else VIDEO_RETENTION_DAYS
        retention_policy = 'archive_opt_in' if archive_opt_in else '30_days'
        video_key = prefix + report_id + '/' + digest[:16] + '.mp4'
        meta = {
            'schema': 1,
            'report_id': report_id,
            'video_id': video_id,
            'sha256': digest,
            'size_bytes': size,
            'content_type': 'video/mp4',
            'object_key': video_key,
            'uploaded_utc': _utc_now(),
            'retention_days': retention_days,
            'retention_policy': retention_policy,
            'archive_opt_in': bool(archive_opt_in),
        }
        uploaded_blob = False
        try:
            client.put_object(
                Bucket=bucket(),
                Key=video_key,
                Body=spool,
                ContentLength=size,
                ContentType='video/mp4',
                Metadata={
                    'sha256': digest,
                    'report-id': report_id,
                    'retention-days': str(retention_days),
                    'retention-policy': retention_policy,
                    'archive-opt-in': 'true' if archive_opt_in else 'false',
                },
            )
            uploaded_blob = True
            stored = client.head_object(Bucket=bucket(), Key=video_key)
            if stored.get('ContentLength') != size or stored.get('Metadata', {}).get('sha256') != digest:
                raise RuntimeError('Storage verification failed')
            try:
                _put_json(client, bucket(), index_key, meta, if_none_match='*')
            except Exception as exc:
                if _is_precondition_failed(exc):
                    winner = json.loads(client.get_object(Bucket=bucket(), Key=index_key)['Body'].read(MAX_BYTES + 1))
                    if isinstance(winner, dict) and winner.get('sha256') == digest:
                        winner_opt_in = bool(winner.get('archive_opt_in', False))
                        return {
                            'stored': True,
                            'already_stored': True,
                            'report_id': report_id,
                            'video_id': winner['video_id'],
                            'size_bytes': winner['size_bytes'],
                            'retention_days': winner.get('retention_days', 0 if winner_opt_in else VIDEO_RETENTION_DAYS),
                            'retention_policy': winner.get('retention_policy', 'archive_opt_in' if winner_opt_in else '30_days'),
                            'archive_opt_in': winner_opt_in,
                        }
                    if hasattr(client, 'delete_object'):
                        try:
                            client.delete_object(Bucket=bucket(), Key=video_key)
                        except Exception:
                            pass
                    raise HTTPException(409, 'A video is already attached to this report') from None
                raise
        except HTTPException:
            raise
        except Exception:
            if uploaded_blob and hasattr(client, 'delete_object'):
                try:
                    client.delete_object(Bucket=bucket(), Key=video_key)
                except Exception:
                    pass
            raise HTTPException(503, 'Video storage was not confirmed; keep your local copy and retry') from None
        return {
            'stored': True,
            'report_id': report_id,
            'video_id': video_id,
            'size_bytes': size,
            'retention_days': retention_days,
            'retention_policy': retention_policy,
            'archive_opt_in': bool(archive_opt_in),
        }

    @router.post('/api/support/reports/{report_id}/video', status_code=201)
    async def upload_video(report_id: str, request: Request):
        if not re.fullmatch(r'OS-[a-f0-9]{24}', report_id):
            raise HTTPException(404, 'Report not found')
        video_limits.accept(request.client.host if request.client else 'unknown')
        if request.headers.get('X-OpenSAAB-Consent') != 'support-video-v1':
            raise HTTPException(400, 'Review and confirm the video before sending')
        retention_hdr = (request.headers.get(VIDEO_RETENTION_HEADER) or '').strip().lower()
        if retention_hdr in ('', VIDEO_RETENTION_DEFAULT):
            archive_opt_in = False
        elif retention_hdr == VIDEO_RETENTION_ARCHIVE:
            archive_opt_in = True
        else:
            raise HTTPException(400, 'Invalid video retention preference')
        if request.headers.get('content-type', '').split(';')[0].strip().lower() != 'video/mp4':
            raise HTTPException(415, 'Expected an MP4 video')
        cl = request.headers.get('content-length')
        if cl is not None:
            try:
                declared = int(cl)
            except ValueError:
                raise HTTPException(400, 'Invalid Content-Length') from None
            if declared < 12:
                raise HTTPException(400, 'Expected an MP4 video')
            if declared > VIDEO_MAX_BYTES:
                raise HTTPException(413, 'Video exceeds the 25 MiB limit')
        await run_in_threadpool(check_video_report, report_id)
        hasher = hashlib.sha256()
        header = bytearray()
        size = 0
        spool = tempfile.SpooledTemporaryFile(max_size=262144)
        try:
            async for chunk in request.stream():
                if not chunk:
                    continue
                size += len(chunk)
                if size > VIDEO_MAX_BYTES:
                    raise HTTPException(413, 'Video exceeds the 25 MiB limit')
                if len(header) < 12:
                    header.extend(chunk[:12 - len(header)])
                    if len(header) >= 12 and not _valid_mp4_header(header):
                        raise HTTPException(400, 'Expected an MP4 video')
                hasher.update(chunk)
                spool.write(chunk)
            if size < 12 or not _valid_mp4_header(header):
                raise HTTPException(400, 'Expected an MP4 video')
            spool.seek(0)
            return await run_in_threadpool(save_video, report_id, hasher.hexdigest(), size, spool, archive_opt_in)
        finally:
            spool.close()

    @router.post('/api/admin/support/probes', status_code=201)
    async def probe(request: Request):
        require_admin(request)
        return await receive(request, probe=True)

    def require_admin(request):
        expected = admin_token()
        supplied = request.headers.get('Authorization', '')
        if not expected or not secrets.compare_digest(supplied, 'Bearer ' + expected):
            raise HTTPException(401, 'Administrator access required')

    def admin(request, report_id):
        require_admin(request)
        if not re.fullmatch(r'OS-[a-f0-9]{24}', report_id):
            raise HTTPException(404, 'Report not found')

    @router.post('/api/admin/support/index/backfill')
    def backfill(request: Request, recompute: bool = False, limit: int = 100, start_after: str = ''):
        """Write identity-index sidecars for stored reports, one page per call. Report bodies are read-only here."""
        require_admin(request)
        if start_after and not re.fullmatch(r'support-reports/v1/OS-[a-f0-9]{24}\.json', start_after):
            raise HTTPException(400, 'Invalid continuation key')
        client = configured()
        trusted, status = manifest()
        listing = client.list_objects_v2(Bucket=bucket(), Prefix=REPORT_PREFIX, MaxKeys=max(1, min(limit, 200)),
                                         **({'StartAfter': start_after} if start_after else {}))
        result = {'scanned': 0, 'written': 0, 'skipped': 0, 'failed': 0, 'manifest_status': status, 'next_start_after': None}
        for item in sorted(listing.get('Contents', []), key=lambda o: o['Key']):
            key = item['Key']
            result['scanned'] += 1
            result['next_start_after'] = key
            m = re.fullmatch(r'support-reports/v1/(OS-[a-f0-9]{24})\.json', key)
            if not m:
                result['skipped'] += 1
                continue
            report_id = m.group(1)
            try:
                if not recompute:
                    try:
                        client.head_object(Bucket=bucket(), Key=INDEX_PREFIX + report_id + '.json')
                        result['skipped'] += 1
                        continue
                    except Exception:
                        pass  # no sidecar yet
                body = client.get_object(Bucket=bucket(), Key=key)['Body'].read(MAX_BYTES + 1)
                if len(body) > MAX_BYTES:
                    raise ValueError('Oversized stored object')
                index = build_index(report_id, json.loads(body), trusted, status)
                index['backfilled'] = True
                _put_json(client, bucket(), INDEX_PREFIX + report_id + '.json', index)
                result['written'] += 1
            except Exception:
                result['failed'] += 1
        if not listing.get('IsTruncated'):
            result['next_start_after'] = None
        return result

    @router.get('/api/admin/support/reports/{report_id}/identity')
    def identity(report_id: str, request: Request):
        """Identity index plus every recorded submission event for one receipt."""
        admin(request, report_id)
        client = configured()
        try:
            body = client.get_object(Bucket=bucket(), Key=REPORT_PREFIX + report_id + '.json')['Body'].read(MAX_BYTES + 1)
            if len(body) > MAX_BYTES:
                raise ValueError('Oversized stored object')
        except Exception:
            raise HTTPException(404, 'Report unavailable') from None
        try:
            index = json.loads(client.get_object(Bucket=bucket(), Key=INDEX_PREFIX + report_id + '.json')['Body'].read(MAX_BYTES + 1))
        except Exception:
            trusted, status = manifest()  # Legacy report without a sidecar: derive, do not write.
            index = build_index(report_id, json.loads(body), trusted, status)
            index['derived_on_read'] = True
        submissions = []
        try:
            listing = client.list_objects_v2(Bucket=bucket(), Prefix=SUBMISSION_PREFIX + report_id + '/', MaxKeys=200)
            for item in sorted(listing.get('Contents', []), key=lambda o: o['Key']):
                submissions.append(json.loads(client.get_object(Bucket=bucket(), Key=item['Key'])['Body'].read(UPLOADER_MAX_BYTES * 4)))
        except Exception:
            submissions = None
        return {'index': index, 'submissions': submissions}

    @router.get('/api/admin/support/reports/{report_id}/video')
    def retrieve_video_meta(report_id: str, request: Request):
        admin(request, report_id)
        try:
            body = configured().get_object(Bucket=bucket(), Key=VIDEO_INDEX_PREFIX + report_id + '.json')['Body'].read(MAX_BYTES + 1)
            if len(body) > MAX_BYTES:
                raise ValueError('Oversized stored object')
            return json.loads(body)
        except HTTPException:
            raise
        except Exception as exc:
            if _is_missing_object(exc):
                raise HTTPException(404, 'Video unavailable') from None
            raise HTTPException(503, 'Report storage is temporarily unavailable') from None

    @router.get('/api/admin/support/reports/{report_id}/video/download')
    def download_video(report_id: str, request: Request):
        admin(request, report_id)
        client = configured()
        try:
            meta = json.loads(client.get_object(Bucket=bucket(), Key=VIDEO_INDEX_PREFIX + report_id + '.json')['Body'].read(MAX_BYTES + 1))
        except Exception as exc:
            if _is_missing_object(exc):
                raise HTTPException(404, 'Video unavailable') from None
            raise HTTPException(503, 'Report storage is temporarily unavailable') from None
        key = meta.get('object_key', '') if isinstance(meta, dict) else ''
        video_id = meta.get('video_id', '') if isinstance(meta, dict) else ''
        valid_prefix = isinstance(key, str) and (
            key.startswith(VIDEO_PREFIX + report_id + '/')
            or key.startswith(VIDEO_ARCHIVE_PREFIX + report_id + '/')
        )
        if not valid_prefix or not re.fullmatch(r'OSV-[a-f0-9]{16}', str(video_id)):
            raise HTTPException(404, 'Video unavailable')
        try:
            obj = client.get_object(Bucket=bucket(), Key=key)
        except Exception as exc:
            if _is_missing_object(exc):
                raise HTTPException(404, 'Video unavailable') from None
            raise HTTPException(503, 'Report storage is temporarily unavailable') from None
        body = obj['Body']
        def stream():
            try:
                while True:
                    chunk = body.read(65536)
                    if not chunk:
                        break
                    yield chunk
            finally:
                close = getattr(body, 'close', None)
                if callable(close):
                    close()
        return StreamingResponse(
            stream(),
            media_type='video/mp4',
            headers={
                'Content-Disposition': f'attachment; filename="{video_id}.mp4"',
                'Cache-Control': 'no-store',
                'X-Content-Type-Options': 'nosniff',
            },
        )

    @router.get('/api/admin/support/reports/{report_id}')
    def retrieve(report_id: str, request: Request):
        admin(request, report_id)
        try:
            obj = configured().get_object(Bucket=bucket(), Key=REPORT_PREFIX + report_id + '.json')
            body = obj['Body'].read(MAX_BYTES + 1)
            if len(body) > MAX_BYTES:
                raise ValueError('Oversized stored object')
            return json.loads(body)
        except HTTPException:
            raise
        except Exception:
            raise HTTPException(404, 'Report unavailable') from None
    return router
