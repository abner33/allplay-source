//! One EGL context per attached window. All GL names die with the context.
use super::scenes::{Pass, Scenes};
use std::{
    collections::HashMap,
    ffi::{c_char, c_void, CString},
    ptr::{null, null_mut},
};
type Ptr = *mut c_void;
type Result<T> = std::result::Result<T, String>;
#[link(name = "android")]
extern "C" {
    fn ANativeWindow_fromSurface(env: Ptr, surface: Ptr) -> Ptr;
    fn ANativeWindow_release(w: Ptr);
    fn ANativeWindow_getFormat(w: Ptr) -> i32;
}
pub struct Window(Ptr);
// A retained NDK reference is moved to the sole EGL owner, never shared.
unsafe impl Send for Window {}
impl Window {
    pub fn format(&self) -> i32 {
        unsafe { ANativeWindow_getFormat(self.0) }
    }
    pub unsafe fn acquire(env: Ptr, surface: Ptr) -> Option<Self> {
        let w = ANativeWindow_fromSurface(env, surface);
        if w.is_null() {
            None
        } else {
            Some(Self(w))
        }
    }
}
impl Drop for Window {
    fn drop(&mut self) {
        unsafe { ANativeWindow_release(self.0) }
    }
}
#[link(name = "EGL")]
extern "C" {
    fn eglGetDisplay(native: Ptr) -> Ptr;
    fn eglInitialize(d: Ptr, major: *mut i32, minor: *mut i32) -> u32;
    fn eglChooseConfig(
        d: Ptr,
        attrs: *const i32,
        config: *mut Ptr,
        size: i32,
        count: *mut i32,
    ) -> u32;
    fn eglGetConfigAttrib(d: Ptr, config: Ptr, key: i32, value: *mut i32) -> u32;
    fn eglCreateContext(d: Ptr, config: Ptr, share: Ptr, attrs: *const i32) -> Ptr;
    fn eglCreateWindowSurface(d: Ptr, config: Ptr, window: Ptr, attrs: *const i32) -> Ptr;
    fn eglMakeCurrent(d: Ptr, draw: Ptr, read: Ptr, c: Ptr) -> u32;
    fn eglDestroySurface(d: Ptr, s: Ptr) -> u32;
    fn eglDestroyContext(d: Ptr, c: Ptr) -> u32;
    fn eglTerminate(d: Ptr) -> u32;
    fn eglReleaseThread() -> u32;
    fn eglSwapBuffers(d: Ptr, s: Ptr) -> u32;
    fn eglPresentationTimeANDROID(d: Ptr, s: Ptr, time: i64) -> u32;
    fn eglGetError() -> i32;
}
#[link(name = "GLESv3")]
extern "C" {
    fn glGetError() -> u32;
    fn glViewport(x: i32, y: i32, w: i32, h: i32);
    fn glCreateShader(kind: u32) -> u32;
    fn glShaderSource(shader: u32, count: i32, strings: *const *const c_char, length: *const i32);
    fn glCompileShader(shader: u32);
    fn glGetShaderiv(s: u32, k: u32, v: *mut i32);
    fn glGetShaderInfoLog(s: u32, len: i32, n: *mut i32, buf: *mut c_char);
    fn glDeleteShader(s: u32);
    fn glCreateProgram() -> u32;
    fn glAttachShader(p: u32, s: u32);
    fn glLinkProgram(p: u32);
    fn glGetProgramiv(p: u32, k: u32, v: *mut i32);
    fn glGetProgramInfoLog(p: u32, len: i32, n: *mut i32, buf: *mut c_char);
    fn glUseProgram(p: u32);
    fn glGetUniformLocation(p: u32, name: *const c_char) -> i32;
    fn glUniform2i(l: i32, a: i32, b: i32);
    fn glUniform1fv(l: i32, n: i32, v: *const f32);
    fn glUniform2fv(l: i32, n: i32, v: *const f32);
    fn glUniform4fv(l: i32, n: i32, v: *const f32);
    fn glEnable(k: u32);
    fn glDisable(k: u32);
    fn glBlendFunc(src: u32, dst: u32);
    fn glClearColor(r: f32, g: f32, b: f32, a: f32);
    fn glClear(mask: u32);
    fn glGenBuffers(n: i32, b: *mut u32);
    fn glBindBuffer(k: u32, b: u32);
    fn glBufferData(k: u32, n: isize, data: *const c_void, usage: u32);
    fn glEnableVertexAttribArray(i: u32);
    fn glDisableVertexAttribArray(i: u32);
    fn glVertexAttribPointer(i: u32, n: i32, ty: u32, norm: u8, stride: i32, p: *const c_void);
    fn glVertexAttribDivisor(i: u32, n: u32);
    fn glDrawArraysInstanced(mode: u32, start: i32, n: i32, count: i32);
    fn glGenTextures(n: i32, t: *mut u32);
    fn glBindTexture(k: u32, t: u32);
    fn glTexParameteri(k: u32, name: u32, v: i32);
    fn glPixelStorei(k: u32, v: i32);
    fn glTexImage2D(
        k: u32,
        level: i32,
        inner: i32,
        w: i32,
        h: i32,
        border: i32,
        format: u32,
        ty: u32,
        data: *const c_void,
    );
    fn glCopyTexSubImage2D(k: u32, level: i32, dx: i32, dy: i32, x: i32, y: i32, w: i32, h: i32);
    fn glGenerateMipmap(k: u32);
    fn glGenFramebuffers(n: i32, b: *mut u32);
    fn glBindFramebuffer(k: u32, b: u32);
    fn glFramebufferTexture2D(k: u32, slot: u32, target: u32, t: u32, level: i32);
    fn glCheckFramebufferStatus(k: u32) -> u32;
    fn glDeleteFramebuffers(n: i32, b: *const u32);
    fn glDeleteTextures(n: i32, t: *const u32);
}
const TEX: u32 = 0x0de1;
const FB: u32 = 0x8d40;
const ARRAY: u32 = 0x8892;
const MIN: u32 = 0x2801;
const BLEND: u32 = 0xbe2;
const FADE: &str = r#"
uniform highp float u_alpha;
VARY highp vec2 uv;
#ifdef VERT
void main(){uv=corner();gl_Position=vec4(uv*2.0-1.0,0.0,1.0);}
#else
uniform sampler2D u_old;
void main(){o_col=vec4(texture(u_old,uv).rgb,1.0)*u_alpha;}
#endif
"#;
macro_rules! shader {
    ($name:literal) => {
        include_str!(concat!(
            "../../shaders/",
            $name,
            ".glsl"
        ))
    };
}
fn source(name: &str) -> &'static str {
    macro_rules! choose{($($s:literal),*)=>{match name{$($s=>shader!($s),)* "fade"=>FADE,_=>unreachable!()}}}
    choose!(
        "bake_noise",
        "space_sky",
        "space_stars",
        "cells_field",
        "cells_cell",
        "draft_paper",
        "draft_line",
        "ridge",
        "pond",
        "cover"
    )
}
struct Program {
    id: u32,
    locations: HashMap<&'static str, i32>,
}
impl Program {
    unsafe fn new(name: &str) -> Result<Self> {
        let id = glCreateProgram();
        let mut ok = 0;
        let mut info = [0u8; 2048];
        let mut len = 0;
        for (ty, stage) in [(0x8b31, "VERT"), (0x8b30, "FRAG")] {
            let shader = glCreateShader(ty);
            let text = format!(
                "#version 300 es\n#define {stage}\n{}\n{}",
                shader!("common"),
                source(name)
            );
            glShaderSource(shader, 1, &text.as_ptr().cast(), &(text.len() as i32));
            glCompileShader(shader);
            glGetShaderiv(shader, 0x8b81, &mut ok);
            if ok == 0 {
                glGetShaderInfoLog(shader, 2048, &mut len, info.as_mut_ptr().cast());
                return Err(format!(
                    "{name}/{stage} {}",
                    String::from_utf8_lossy(&info[..len as usize])
                ));
            }
            glAttachShader(id, shader);
            glDeleteShader(shader);
        }
        glLinkProgram(id);
        glGetProgramiv(id, 0x8b82, &mut ok);
        if ok == 0 {
            glGetProgramInfoLog(id, 2048, &mut len, info.as_mut_ptr().cast());
            return Err(format!(
                "{name}/link {}",
                String::from_utf8_lossy(&info[..len as usize])
            ));
        }
        Ok(Self {
            id,
            locations: HashMap::new(),
        })
    }
    unsafe fn set(&mut self, name: &'static str, v: &[f32]) {
        let l = *self
            .locations
            .entry(name)
            .or_insert_with(|| glGetUniformLocation(self.id, CString::new(name).unwrap().as_ptr()));
        if l < 0 {
            return;
        }
        match name {
            "u_grid" => glUniform2i(l, v[0] as i32, v[1] as i32),
            "u_drop" => glUniform4fv(l, 10, v.as_ptr()),
            "u_half" | "u_van" | "u_drift" => glUniform2fv(l, 1, v.as_ptr()),
            _ => glUniform1fv(l, v.len() as i32, v.as_ptr()),
        }
    }
}
pub struct Gl {
    d: Ptr,
    c: Ptr,
    s: Ptr,
    _window: Window,
    programs: HashMap<&'static str, Program>,
    pub w: i32,
    pub h: i32,
    buffer: u32,
    noise: u32,
    cover: u32,
    hist: u32,
    fade: u32,
    skip_fade: bool,
    pub half: [f64; 2],
    short: f64,
}
impl Drop for Gl {
    fn drop(&mut self) {
        unsafe {
            eglMakeCurrent(self.d, null_mut(), null_mut(), null_mut());
            if !self.s.is_null() {
                eglDestroySurface(self.d, self.s);
            }
            if !self.c.is_null() {
                eglDestroyContext(self.d, self.c);
            }
            eglTerminate(self.d);
            eglReleaseThread();
        }
    }
}
unsafe fn texture(id: &mut u32, w: i32, h: i32, data: *const c_void, repeat: bool, fmt: u32) {
    if *id == 0 {
        glGenTextures(1, id);
    }
    glBindTexture(TEX, *id);
    glPixelStorei(0x0cf5, 1);
    let inner = match fmt {
        0x1903 => 0x8229,
        0x1907 => 0x8051,
        _ => 0x8058,
    };
    glTexImage2D(TEX, 0, inner, w, h, 0, fmt, 0x1401, data);
    for axis in [0x2802, 0x2803] {
        glTexParameteri(TEX, axis, if repeat { 0x2901 } else { 0x812f });
    }
    glTexParameteri(TEX, MIN, if fmt == 0x1903 { 0x2600 } else { 0x2601 });
    glTexParameteri(TEX, 0x2800, 0x2601);
}
unsafe fn mipmap() {
    glGenerateMipmap(TEX);
    glTexParameteri(TEX, MIN, 0x2703);
}
fn error() -> String {
    format!("EGL_{:x}", unsafe { eglGetError() })
}
impl Gl {
    pub fn new(window: Window, w: i32, h: i32) -> Result<Self> {
        unsafe {
            let d = eglGetDisplay(null_mut());
            if d.is_null() || eglInitialize(d, null_mut(), null_mut()) == 0 {
                return Err(error());
            }
            let short = w.min(h) as f64;
            let mut g = Self {
                d,
                c: null_mut(),
                s: null_mut(),
                _window: window,
                programs: HashMap::new(),
                w,
                h,
                buffer: 0,
                noise: 0,
                cover: 0,
                hist: 0,
                fade: 0,
                skip_fade: false,
                half: [w as f64 / short, h as f64 / short],
                short,
            };
            let mut n = 0;
            let attrs = [
                0x3033, 4, 0x3040, 0x40, 0x3024, 8, 0x3023, 8, 0x3022, 8, 0x3038,
            ];
            if eglChooseConfig(d, attrs.as_ptr(), null_mut(), 0, &mut n) == 0 || n <= 0 {
                return Err(error());
            }
            let mut configs = vec![null_mut(); n as usize];
            if eglChooseConfig(d, attrs.as_ptr(), configs.as_mut_ptr(), n, &mut n) == 0 {
                return Err(error());
            }
            let config = configs
                .into_iter()
                .take(n as usize)
                .find(|&candidate| {
                    [0x3024, 0x3023, 0x3022].iter().all(|&key| {
                        let mut bits = 0;
                        eglGetConfigAttrib(d, candidate, key, &mut bits) != 0 && bits == 8
                    })
                })
                .ok_or("no RGB8 EGL config")?;
            g.c = eglCreateContext(d, config, null_mut(), [0x3098, 3, 0x3038].as_ptr());
            if g.c.is_null() {
                return Err(error());
            }
            g.s = eglCreateWindowSurface(d, config, g._window.0, null());
            if g.s.is_null() || eglMakeCurrent(d, g.s, g.s, g.c) == 0 {
                return Err(error());
            }
            glGenBuffers(1, &mut g.buffer);
            Ok(g)
        }
    }
    pub fn clear_art(&mut self) {
        if self.cover != 0 {
            unsafe {
                glDeleteTextures(1, &self.cover);
            }
            self.cover = 0;
        }
    }
    pub fn art(&mut self, rgba: &[u32]) {
        assert_eq!(rgba.len(), 512 * 512);
        unsafe {
            texture(
                &mut self.cover,
                512,
                512,
                rgba.as_ptr().cast(),
                false,
                0x1908,
            );
            mipmap();
        }
    }
    unsafe fn noise(&mut self) -> Result<()> {
        let mut fb = 0;
        texture(&mut self.noise, 512, 512, null(), true, 0x1908);
        glGenFramebuffers(1, &mut fb);
        glBindFramebuffer(FB, fb);
        glFramebufferTexture2D(FB, 0x8ce0, TEX, self.noise, 0);
        if glCheckFramebufferStatus(FB) != 0x8cd5 {
            return Err("noise framebuffer".into());
        }
        glViewport(0, 0, 512, 512);
        self.draw(Pass::new("bake_noise", 1, 0), 0)?;
        glBindTexture(TEX, self.noise);
        mipmap();
        glBindFramebuffer(FB, 0);
        glDeleteFramebuffers(1, &fb);
        glViewport(0, 0, self.w, self.h);
        Ok(())
    }
    unsafe fn draw(&mut self, p: Pass, tex: u32) -> Result<()> {
        if let std::collections::hash_map::Entry::Vacant(e) = self.programs.entry(p.name) {
            e.insert(Program::new(p.name)?);
        }
        let program = self.programs.get_mut(p.name).unwrap();
        glUseProgram(program.id);
        if tex != 0 {
            glBindTexture(TEX, tex);
        } // Every pass uses at most one sampler, unit zero.
        program.set("u_half", &self.half.map(|x| x as f32));
        program.set("u_px", &[(2. / self.short) as f32]);
        for (key, v) in &p.uniforms {
            program.set(key, v);
        }
        if p.blend == 0 {
            glDisable(BLEND);
        } else {
            glEnable(BLEND);
            glBlendFunc(1, if p.blend == 2 { 1 } else { 0x303 });
        }
        let stride = if p.name == "draft_line" { 40 } else { 32 };
        let attributes = if p.data.is_empty() {
            0
        } else if stride == 40 {
            3
        } else {
            2
        };
        if attributes != 0 {
            glBindBuffer(ARRAY, self.buffer);
            glBufferData(
                ARRAY,
                (p.data.len() * 4) as isize,
                p.data.as_ptr().cast(),
                0x88e0,
            );
            for i in 0..attributes {
                glEnableVertexAttribArray(i);
                glVertexAttribPointer(
                    i,
                    if i == 2 { 2 } else { 4 },
                    0x1406,
                    0,
                    stride,
                    (i as usize * 16) as *const c_void,
                );
                glVertexAttribDivisor(i, 1);
            }
        }
        glDrawArraysInstanced(5, 0, p.vertices, p.count);
        for i in 0..attributes {
            glDisableVertexAttribArray(i);
        }
        let err = glGetError();
        if err != 0 {
            return Err(format!("{} GL_{err:x}", p.name));
        }
        Ok(())
    }
    unsafe fn scene(
        &mut self,
        state: &Scenes,
        index: usize,
        calm: bool,
        reduced: bool,
    ) -> Result<()> {
        glViewport(0, 0, self.w, self.h);
        let (r, g, b) = match index {
            3 => (0.01, 0.012, 0.03),
            4 => (0.008, 0.016, 0.035),
            _ => (0.03, 0.03, 0.04),
        };
        glClearColor(r, g, b, 1.);
        glClear(0x4000);
        if index <= 1 && self.noise == 0 {
            self.noise()?;
        }
        if index == 3 {
            texture(
                &mut self.hist,
                7,
                44,
                state.history.as_ptr().cast(),
                false,
                0x1903,
            );
        }
        for p in state.passes(index, self.half, self.short, calm, reduced) {
            let tex = match p.name {
                "space_sky" | "cells_field" => self.noise,
                "ridge" => self.hist,
                "cover" if self.cover == 0 => return Err("cover missing texture".into()),
                "cover" => self.cover,
                _ => 0,
            };
            self.draw(p, tex)?;
        }
        Ok(())
    }
    pub fn frame(
        &mut self,
        state: &Scenes,
        index: usize,
        transition: Option<(usize, f32)>,
        calm: bool,
        reduced: bool,
    ) -> Result<()> {
        unsafe {
            let mut transition = transition;
            if let Some((old, _)) = transition {
                if !self.skip_fade {
                    self.scene(state, old, calm, reduced)?;
                    if self.fade == 0 {
                        texture(&mut self.fade, self.w, self.h, null(), false, 0x1907);
                    }
                    glBindTexture(TEX, self.fade);
                    glCopyTexSubImage2D(TEX, 0, 0, 0, 0, 0, self.w, self.h);
                    let err = glGetError();
                    if err != 0 {
                        super::display::fade_error(format!("copy GL_{err:x}"));
                        for _ in 0..8 {
                            if glGetError() == 0 {
                                break;
                            }
                        }
                        self.skip_fade = true;
                    }
                }
                if self.skip_fade {
                    transition = None;
                }
            } else {
                self.skip_fade = false;
                if self.fade != 0 {
                    glDeleteTextures(1, &self.fade);
                    self.fade = 0;
                }
            }
            self.scene(state, index, calm, reduced)?;
            if let Some((_, alpha)) = transition {
                let mut p = Pass::new("fade", 1, 1);
                p.uniforms.push(("u_alpha", vec![alpha]));
                if let Err(e) = self.draw(p, self.fade) {
                    super::display::fade_error(e);
                    self.skip_fade = true;
                    self.scene(state, index, calm, reduced)?;
                }
            }
            Ok(())
        }
    }
    pub fn swap(&self, want: i64) -> Result<()> {
        unsafe {
            if eglPresentationTimeANDROID(self.d, self.s, want) == 0
                || eglSwapBuffers(self.d, self.s) == 0
            {
                return Err(error());
            }
            Ok(())
        }
    }
}
