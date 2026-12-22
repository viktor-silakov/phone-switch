"""touch.py tap "text" | tapid <id part> | xy <x> <y> | swipe | list | shot <file>: drives the phone screen as a plugged-in touch screen."""
import json,re,subprocess,sys,os
A=[os.path.expanduser('~/Library/Android/sdk/platform-tools/adb'),'-d']
def sh(c,i=None): return subprocess.run(A+['shell',c],input=i,capture_output=True,text=True,timeout=40).stdout
def nodes():
    sh('uiautomator dump /data/local/tmp/ps-ui.xml'); x=sh('cat /data/local/tmp/ps-ui.xml; rm -f /data/local/tmp/ps-ui.xml')
    r=[]
    for n in re.findall(r'<node [^>]*>',x):
        g=lambda k:(re.search(r' %s="([^"]*)"'%k,n) or [0,''])[1]
        b=list(map(int,re.findall(r'\d+',g('bounds')))); r.append((g('text') or g('content-desc'),g('resource-id'),g('package'),g('enabled'),b))
    return r
D=[5,13,9,4,161,1,9,34,161,2,9,66,21,0,37,1,117,1,149,1,129,2,149,7,129,3,9,81,37,15,117,8,149,1,129,2,5,1,9,48,38,255,127,117,16,149,1,129,2,9,49,129,2,192,5,13,9,84,37,1,117,8,149,1,129,2,192]
def act(points):
    def rep(x,y,on):
        X=int(x/1080*32767);Y=int(y/2400*32767); return {"id":1,"command":"report","report":[1 if on else 0,1,X&255,X>>8,Y&255,Y>>8,1]}
    d=lambda ms:{"id":1,"command":"delay","duration":ms}
    s=[{"id":1,"command":"register","name":"phone-switch touch","vid":0x18d1,"pid":0x4ee1,"bus":"usb","descriptor":D},d(1200)]
    for x,y in points: s+=[rep(x,y,1),d(25)]
    s+=[d(50),rep(*points[-1],0),d(400)]
    out=sh('hid -','\n'.join(map(json.dumps,s))+'\n')
    if out.strip(): print('hid:',out[:300])
c=sys.argv[1]
if c in('tap','tapid'):
    m=[n for n in nodes() if (n[0].strip().lower()==sys.argv[2].lower() if c=='tap' else sys.argv[2] in n[1])]
    if not m: sys.exit('not found: '+sys.argv[2])
    b=m[0][4]; act([((b[0]+b[2])/2,(b[1]+b[3])/2)]); print('tapped',sys.argv[2])
elif c=='xy': act([(int(sys.argv[2]),int(sys.argv[3]))])
elif c=='swipe': act([(540,1900-i*70) for i in range(20)])
elif c=='list':
    for n in nodes():
        if n[0]: print(n[2].split('.')[-1],'|',n[0][:150],'|',n[1].split('/')[-1],'|',n[4],n[3])
elif c=='shot':
    open(sys.argv[2],'wb').write(subprocess.run(A+['exec-out','screencap','-p'],capture_output=True).stdout); subprocess.run(['sips','-Z','1000',sys.argv[2]],capture_output=True)
