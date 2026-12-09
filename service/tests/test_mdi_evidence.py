import copy
import json
import sys
import unittest
from pathlib import Path
sys.path.insert(0,str(Path(__file__).resolve().parents[1]))
import support_reports_api as api

class MdiEvidence(unittest.TestCase):
    def setUp(self):
        self.outcome={'schema':1,'stage':'adapter_identity','failure_category':'mdi_discovery_timeout',
                      'native_launched':False,'discovery_elapsed_ms':8000,'transport_cleanup_ok':True}
        self.cleanup={'schema':1,'source':'native','cleanup_replies_ok':6,'cleanup_replies_total':6,
                      'serial_closed':True,'cleanup_confirmed':True}
        self.report={'format':1,'app':'com.opensaab.tech2','android_api':36,'description':'Synthetic evidence fixture',
                     'recent_sessions':[{'adapter':'mdi','mdi_outcome':self.outcome,'native_cleanup':self.cleanup}]}
    def test_fixed_mdi_outcome_and_native_cleanup_accepted(self):
        api.parse_report(json.dumps(self.report).encode())
    def test_mdi_private_fields_and_bad_types_rejected(self):
        for key,value in [('vin','PRIVATE'),('stage',[]),('stage','private text'),('native_launched',1),
                          ('child_exit_code',256),('discovery_elapsed_ms',60001),('failure_category','raw error')]:
            with self.subTest(key=key,value=value):
                r=copy.deepcopy(self.report);r['recent_sessions'][0]['mdi_outcome'][key]=value
                with self.assertRaises(ValueError):api.parse_report(json.dumps(r).encode())
    def test_cleanup_does_not_claim_more_than_the_evidence(self):
        for update in [{'serial_closed':False},{'cleanup_replies_ok':7},{'cleanup_replies_ok':5},
                       {'cleanup_skipped_reason':'raw error'},{'raw_payload':'PRIVATE'}]:
            with self.subTest(update=update):
                r=copy.deepcopy(self.report);r['recent_sessions'][0]['native_cleanup'].update(update)
                with self.assertRaises(ValueError):api.parse_report(json.dumps(r).encode())
    def test_disconnected_cleanup_is_not_success(self):
        self.cleanup.update(cleanup_replies_ok=0,cleanup_replies_total=0,serial_closed=False,
                            cleanup_confirmed=False,cleanup_skipped_reason='serial_disconnected')
        api.parse_report(json.dumps(self.report).encode())
    def test_host_release_artifact_and_mxplus_host_transport_accepted(self):
        r=copy.deepcopy(self.report)
        r['recent_sessions'][0]['diagnostic_evidence']={
            'schema':2,'adapter':'mdi','session_mode':'full_native','last_operation':'connection',
            'primary_reason':'PROTOCOL_OR_PROCESS_ERROR',
            'artifacts':{'report.json':'missing','crash.json':'missing','session-end.json':'missing',
                         'host-performance.json':'missing','connection-evidence.json':'available',
                         'cleanup-evidence.json':'missing','result.json':'missing','host-release.json':'available'}
        }
        api.parse_report(json.dumps(r).encode())
        r['recent_sessions'][0]['diagnostic_evidence']['adapter']='obdlink'
        r['recent_sessions'][0]['diagnostic_evidence']['host_transport']={
            'bluetooth_release':'retained_for_security','protocol_cleanup':'succeeded','child_exit_code':0,
            'process_dead':True,'forced_termination':False,'security_transport_retained':True,'workflow_qualified':False,
            'timing':{'clock':'android_elapsed_realtime','connect_started_elapsed_ms':100,'prior_confirmed_release_elapsed_ms':None,'confirmed_release_elapsed_ms':900}
        }
        api.parse_report(json.dumps(r).encode())
    def test_invalid_host_transport_and_management_subreasons_rejected(self):
        r=copy.deepcopy(self.report)
        r['recent_sessions'][0]['mdi_outcome'].update(
            stage='handshake',failure_category='mdi_management_bootstrap_failed',
            management_reason='pdu_already_running',management_acknowledged=False,pdu_version='2.5.33.154'
        )
        api.parse_report(json.dumps(r).encode())
        for bad_mdi in [{'management_reason':'raw private text'},{'management_acknowledged':1},{'pdu_version':'2.5.33.154 SN1234'}]:
            with self.subTest(bad_mdi=bad_mdi):
                bad=copy.deepcopy(r);bad['recent_sessions'][0]['mdi_outcome'].update(bad_mdi)
                with self.assertRaises(ValueError):api.parse_report(json.dumps(bad).encode())
        bad_ht=copy.deepcopy(self.report)
        bad_ht['recent_sessions'][0]['diagnostic_evidence']={
            'schema':2,'adapter':'obdlink','artifacts':{'host-release.json':'available'},
            'host_transport':{'bluetooth_release':'invalid_state'}
        }
        with self.assertRaises(ValueError):api.parse_report(json.dumps(bad_ht).encode())
        bad_free=copy.deepcopy(self.report);bad_free['bluetooth_release']='succeeded'
        with self.assertRaises(ValueError):api.parse_report(json.dumps(bad_free).encode())

if __name__=='__main__':unittest.main()
