"""Offline integration smoke against an isolated Compose stack, no provider calls."""
import argparse
import json
from pathlib import Path
import urllib.request

parser=argparse.ArgumentParser();parser.add_argument('--check-only',action='store_true');args=parser.parse_args()
settings=dict(line.split('=',1) for line in Path('.env').read_text().splitlines() if '=' in line and not line.startswith('#'))
base='http://127.0.0.1:8090'
def request(path,body=None,token=None,method=None):
    headers={'Content-Type':'application/json'}
    if token:headers['Authorization']='Bearer '+token
    with urllib.request.urlopen(urllib.request.Request(base+path,data=json.dumps(body).encode() if body is not None else None,headers=headers,method=method),timeout=30) as response:
        content=response.read().decode()
        if 'text/event-stream' in response.headers.get('Content-Type',''):return content
        return json.loads(content) if content else None

token=request('/api/auth/login',{'username':'admin','password':settings['ADMIN_PASSWORD']})['token']
fixture=Path('integration-fixture.json')
if not args.check_only:
    def master(kind,parent=None):return request('/api/masters/'+kind,{'code':'CI-'+kind,'name':'组合验收-'+kind,'parentId':parent,'properties':{}},token)['id']
    wh=master('warehouse');zone=master('zone',wh);loc=master('location',zone);product=master('product')
    doc=request('/api/documents',{'kind':'INBOUND','lines':[{'productId':product,'locationId':loc,'quantity':100}]},token)['id']
    assert request('/api/inventory',token=token)==[]
    request(f'/api/documents/{doc}/submit',token=token,method='POST');request(f'/api/documents/{doc}/approve',token=token,method='POST');request(f'/api/documents/{doc}/approve',token=token,method='POST')
    cid=request('/agent/conversations',{'title':'组合验收'},token)['id']
    stream=request(f'/agent/conversations/{cid}/chat',{'content':'当前库存有哪些？'},token)
    assert '"type": "done"' in stream and '100' in stream
    fixture.write_text(json.dumps({'cid':cid}),encoding='utf-8')
data=json.loads(fixture.read_text())
assert request('/api/inventory',token=token)[0]['quantity']==100
assert len(request('/api/events',token=token))==1
assert len(request(f'/agent/conversations/{data["cid"]}',token=token)['messages'])==2
with urllib.request.urlopen(base,timeout=10) as response:
    assert 'id="app"' in response.read().decode();assert response.headers.get('Content-Security-Policy')
print(json.dumps({'passed':True,'phase':'after-restart' if args.check_only else 'first-start','stock':100,'ledger_rows':1,'chat_messages':2,'mode':'offline'}))
