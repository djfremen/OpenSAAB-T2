import copy,json,sys,unittest
from pathlib import Path
sys.path.insert(0,str(Path(__file__).resolve().parents[1]))
import support_reports_api as api

class UsbTracking(unittest.TestCase):
    def setUp(self):
        self.event={'usb_event':'CONFIG_SELECT','elapsed_ms':1100,'requested_configuration':2,'result_code':1,'attempt_id':'00000000-0000-0000-0000-000000000081'}
        self.run={'tracking_id':'00000000-0000-0000-0000-000000000082','version':'0.3.0-dev.usbtrace.1','created_utc':'2026-12-10T20:00:00Z','dropped_events':0,'usb_events':[self.event]}
        self.tracking={'schema':1,'scope':'process_lifetime_foreground_poll','tracking_runs':[self.run]}
        self.report={'format':1,'app':'com.opensaab.tech2','android_api':37,'description':'Synthetic USB evidence','usb_tracking':self.tracking}
    def test_accept(self):
        self.assertEqual(json.loads(api.parse_report(json.dumps(self.report).encode())),self.report)
    def test_private_fields_types_and_unbounded_events_rejected(self):
        for key,value in [('serial','PRIVATE'),('raw_payload','PRIVATE'),('usb_path','PRIVATE'),('usb_event','PRIVATE'),('usb_event',[]),('result_code',True),('result_code',-2),('result_code',65536),('elapsed_ms',-1),('attempt_id','private'),('permission_granted',1)]:
            with self.subTest(key=key,value=value):
                report=copy.deepcopy(self.report);report['usb_tracking']['tracking_runs'][0]['usb_events'][0][key]=value
                with self.assertRaises(ValueError):api.parse_report(json.dumps(report).encode())
        for update in [{'serial':'PRIVATE'},{'usb_events':[self.event]*65},{'created_utc':'private'},{'dropped_events':True}]:
            report=copy.deepcopy(self.report);report['usb_tracking']['tracking_runs'][0].update(update)
            with self.assertRaises(ValueError):api.parse_report(json.dumps(report).encode())
        self.tracking['tracking_runs']=[self.run]*3
        with self.assertRaises(ValueError):api.parse_report(json.dumps(self.report).encode())
