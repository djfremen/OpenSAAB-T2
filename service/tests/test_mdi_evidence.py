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

if __name__=='__main__':unittest.main()
