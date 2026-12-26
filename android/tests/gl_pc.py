"""Compile the embedded ES 3 shaders on an SDK software pbuffer, without a device."""
from ctypes import CDLL, c_int as I, c_void_p as P, c_char_p as S, byref, create_string_buffer
from pathlib import Path
import os, re
root=Path(__file__).resolve().parents[2]
shaders=root/"core/shaders"
libs=Path(os.environ["LOCALAPPDATA"])/"Android/Sdk/emulator/lib64/gles_swiftshader"
dlls=os.add_dll_directory(str(libs))
egl=CDLL(str(libs/"libEGL.dll"))
gl=CDLL(str(libs/"libGLESv2.dll"))
for name in ("eglGetDisplay","eglCreateContext","eglCreatePbufferSurface"):
    getattr(egl,name).restype=P
d=P(egl.eglGetDisplay(None))
assert egl.eglInitialize(d,None,None)
attrs=(I*5)(0x3033,1,0x3040,0x40,0x3038)
config=P()
n=I()
assert egl.eglChooseConfig(d,attrs,None,0,byref(n)) and n.value
configs=(P*n.value)()
assert egl.eglChooseConfig(d,attrs,configs,n.value,byref(n))
def bits(config):
    v=I()
    for key in (0x3024,0x3023,0x3022,0x3021):
        assert egl.eglGetConfigAttrib(d,config,key,byref(v))
        yield v.value
rgb=[P(x) for x in configs if tuple(bits(P(x)))==(8,8,8,0)]
assert rgb,sorted(set(tuple(bits(P(x))) for x in configs))
config=rgb[0]
surface=P(egl.eglCreatePbufferSurface(d,config,(I*5)(0x3057,64,0x3056,64,0x3038)))
ctx=P(egl.eglCreateContext(d,config,None,(I*3)(0x3098,3,0x3038)))
assert egl.eglMakeCurrent(d,surface,surface,ctx)
gl.glGetString.restype=S
print(gl.glGetString(0x1f02),tuple(bits(config)))
def copy(internal,fmt):
    name=I()
    gl.glGenTextures(1,byref(name))
    gl.glBindTexture(0x0de1,name.value)
    gl.glTexImage2D(0x0de1,0,internal,64,64,0,fmt,0x1401,None)
    assert gl.glGetError()==0
    gl.glCopyTexSubImage2D(0x0de1,0,0,0,0,0,64,64)
    error=gl.glGetError()
    gl.glDeleteTextures(1,byref(name))
    return error
print("old RGBA8",hex(copy(0x8058,0x1908)))
code=(root/"core/src/viz/gl.rs").read_text(encoding="utf8")
rgb8="0x8051" in code
result=copy(0x8051,0x1907) if rgb8 else copy(0x8058,0x1908)
assert result==0,hex(result)
print("PASS fade copy")
sources={f.stem:f.read_text(encoding="utf8") for f in shaders.glob("*.glsl")}
common=sources.pop("common")
sources["fade"]=re.search('const FADE: &str = r#"(.*?)"#;', (root/"core/src/viz/gl.rs").read_text(encoding="utf8"),re.S)[1]
for name,body in sources.items():
    program=gl.glCreateProgram()
    status=I()
    log=create_string_buffer(4096)
    for stage,ty in [("VERT",0x8b31),("FRAG",0x8b30)]:
        shader=gl.glCreateShader(ty)
        text=S(f"#version 300 es\n#define {stage}\n{common}\n{body}".encode())
        gl.glShaderSource(shader,1,byref(text),None)
        gl.glCompileShader(shader)
        gl.glGetShaderiv(shader,0x8b81,byref(status))
        gl.glGetShaderInfoLog(shader,len(log),None,log)
        assert status.value,(name,stage,log.value)
        gl.glAttachShader(program,shader)
        gl.glDeleteShader(shader)
    gl.glLinkProgram(program)
    gl.glGetProgramiv(program,0x8b82,byref(status))
    gl.glGetProgramInfoLog(program,len(log),None,log)
    assert status.value,(name,log.value)
    gl.glDeleteProgram(program)
    print("PASS",name)
egl.eglMakeCurrent(d,None,None,None)
egl.eglDestroyContext(d,ctx)
egl.eglDestroySurface(d,surface)
egl.eglTerminate(d)
