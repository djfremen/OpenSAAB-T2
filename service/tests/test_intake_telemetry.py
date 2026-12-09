import json
import unittest
from fastapi import FastAPI
from fastapi.testclient import TestClient
from service.support_reports_api import make_router, REJECTION_PREFIX, PROBE_PREFIX, REPORT_PREFIX
from service.tests.test_support_reports import Store

class IntakeTelemetry(unittest.TestCase):
    def setUp(self):
        self.store=Store();app=FastAPI()
        app.include_router(make_router(lambda:self.store,lambda:'test',lambda:'test-only-admin'))
        self.client=TestClient(app)
        self.headers={'X-OpenSAAB-Consent':'support-report-v1'}
        self.report={'format':1,'app':'com.opensaab.tech2','android_api':36,'version':'0.2.30-preview.3','description':'PRIVATE_DESCRIPTION','recent_sessions':[]}
    def metrics(self):
        return [json.loads(v[0]) for k,v in self.store.objects.items() if k.startswith(REJECTION_PREFIX)]
    def test_400_counter_has_only_safe_fixed_metadata(self):
        bad={**self.report,'raw_private_field':'PRIVATE_BODY'}
        for _ in range(3):self.assertEqual(400,self.client.post('/api/support/reports',json=bad,headers=self.headers).status_code)
        rows=self.metrics();self.assertEqual(1,len(rows));row=rows[0]['counts'][0]
        self.assertEqual({'reject_reason_code':'invalid_report','http_status':400,'claimed_platform':'android','claimed_app_version':'0.2.30-preview.3','count':3},row)
        self.assertNotIn('PRIVATE',json.dumps(rows));self.assertFalse(any(k.startswith(REPORT_PREFIX) for k in self.store.objects))
    def test_malformed_and_private_identity_stay_unknown(self):
        self.client.post('/api/support/reports',content=b'{PRIVATE',headers={**self.headers,'Content-Type':'application/json'})
        self.client.post('/api/support/reports',json={**self.report,'version':'PRIVATE_TOKEN','raw':'PRIVATE'},headers=self.headers)
        self.assertTrue(all(r['claimed_app_version']=='unknown' for m in self.metrics() for r in m['counts']))
        self.assertNotIn('PRIVATE',json.dumps(self.metrics()))
    def test_probe_requires_admin_and_stays_out_of_reports_and_sidecars(self):
        route='/api/admin/support/probes'
        self.assertEqual(401,self.client.post(route,json=self.report,headers=self.headers).status_code)
        headers={**self.headers,'Authorization':'Bearer test-only-admin'}
        first=self.client.post(route,json=self.report,headers=headers)
        self.assertEqual(201,first.status_code);rid=first.json()['report_id']
        self.assertIn(PROBE_PREFIX+rid+'.json',self.store.objects)
        self.assertFalse(any(k.startswith(('support-reports/','support-index/','support-submissions/')) for k in self.store.objects))
        real=self.client.post('/api/support/reports',json=self.report,headers={**self.headers,'X-OpenSAAB-Probe':'true'})
        self.assertEqual(201,real.status_code);self.assertIn(REPORT_PREFIX+real.json()['report_id']+'.json',self.store.objects)
    def test_mxplus_fixed_context_and_refusal_flags_stay_strict(self):
        r={**self.report,'recent_sessions':[{'adapter':'obdlink','emulation_context':{'schema':1,'profile':'mxp_full_native','deadline_enforced':False},'session_end':{'reason':'unsupported_operation','blocked_request_sent':False}}]}
        self.assertEqual(201,self.client.post('/api/support/reports',json=r,headers=self.headers).status_code)
        import copy
        for mutation in [('deadline_enforced',1),('profile','private text')]:
            bad=copy.deepcopy(r);bad['recent_sessions'][0]['emulation_context'][mutation[0]]=mutation[1]
            self.assertEqual(400,self.client.post('/api/support/reports',json=bad,headers=self.headers).status_code)
        bad=copy.deepcopy(r);bad['recent_sessions'][0]['session_end']['blocked_request_sent']=True
        self.assertEqual(400,self.client.post('/api/support/reports',json=bad,headers=self.headers).status_code)

    def test_telemetry_failure_preserves_rejection_and_no_raw_exception(self):
        self.store.put_object=lambda **kw:(_ for _ in ()).throw(RuntimeError('PRIVATE_STORAGE'))
        with self.assertLogs(make_router.__module__,level='WARNING') as captured:
            result=self.client.post('/api/support/reports',json={**self.report,'raw':'PRIVATE'},headers=self.headers)
        self.assertEqual(400,result.status_code);self.assertNotIn('PRIVATE',str(captured.output))

if __name__=='__main__':unittest.main()
