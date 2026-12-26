"""Windows DLL, invisible D3D11 output. Run from workspace root."""
from pathlib import Path
import ctypes as c, os
m=c.CDLL(os.environ["LIBMPV"])
m.mpv_create.restype=c.c_void_p
h=c.c_void_p(m.mpv_create())
m.mpv_set_option_string(h,b"config",b"no")
u=c.windll.user32
u.CreateWindowExW.restype=c.c_void_p
win=c.c_void_p(u.CreateWindowExW(0,'STATIC','allplay test',0x80000000,0,0,640,360,0,0,0,0))
assert win
for k,v in [('wid',str(win.value)),('vo','gpu'),('gpu-api','d3d11'),('keep-open','yes'),('screenshot-format','png')]:
 assert m.mpv_set_option_string(h,k.encode(),v.encode())==0
m.mpv_set_option_string(h,b"ao",b"null")
assert m.mpv_initialize(h)==0
m.mpv_get_property_string.restype=c.c_char_p
def get(k):return m.mpv_get_property_string(h,k.encode())

import time
def setp(k,v):return m.mpv_set_property_string(h,k.encode(),v.encode())
def cmd(*args):return m.mpv_command(h,(c.c_char_p*(len(args)+1))(*(x.encode() for x in args)))
setp("pause","yes")
def load(url):
 assert cmd("loadfile",url)==0
 time.sleep(.32)

folder=Path("core/target/compare5b").resolve()
folder.mkdir(exist_ok=True)
def capture(name):
 time.sleep(.5)
 assert get("current-vo")==b"gpu"
 print(get('current-vo'),get('video-params/pixelformat'),get('time-pos'),get('frame-drop-count'))
 target=folder/(name+'.png')
 assert cmd('screenshot-to-file',str(target),'window')==0
 assert target.stat().st_size>2000
def gradient(ten):
 load("av://lavfi:nullsrc=s=320x180:r=60:d=10,format="+("yuv420p10le" if ten else "yuv420p")+",geq=lum='X/W*"+("876+64" if ten else "219+16")+"':cb="+("512:cr=512" if ten else "128:cr=128"))

def opts(pairs):
 for k,v in pairs.items():assert setp('file-local-options/'+k,v)==0,(k,v)
high=dict(scale="ewa_lanczossharp",cscale="ewa_lanczos",dscale="mitchell",deband="yes")
high["temporal-dither"]="yes"
try:
 for k,v in [('target-trc','bt.1886'),('target-prim','bt.709'),('tone-mapping','mobius'),('hdr-compute-peak','no')]:
  assert setp(k,v)==0
 for ten in [False,True]:
  name="gradient10" if ten else "gradient8"
  gradient(ten)
  assert get('video-params/pixelformat')==(b'yuv420p10' if ten else b'yuv420p')
  default={k:get(k).decode() for k in high}
  capture(name+'-base')
  t=get("time-pos")
  opts(high)
  capture(name+'-high')
  assert get("time-pos")==t
  assert setp("pause","no")==0
  for label in ["high","base"]:
   if label=="base":opts(default)
   time.sleep(.3)
   def counters():return [int(get(k) or 0) for k in ["frame-drop-count","decoder-frame-drop-count"]]
   start=counters()
   pos=float(get("time-pos"))
   time.sleep(2)
   delta=float(get("time-pos"))-pos
   print(name,label,round(delta,3),[x-y for x,y in zip(counters(),start)])
   assert delta>1.5
  assert setp("pause","yes")==0
  print("PASS",name)
 load("core/tests/media/video.mp4")
 assert setp("pause","no")==0
 for path in ["no","d3d11va","no"]:
  assert setp("hwdec",path)==0
  time.sleep(.7)
  t=float(get("time-pos"))
  time.sleep(.5)
  print(path,get("hwdec-current"),t,get("time-pos"))
  assert float(get("time-pos"))>t+.2
finally:
 m.mpv_terminate_destroy(h)
 u.DestroyWindow(win)
