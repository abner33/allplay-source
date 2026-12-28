use crate::{Engine, Event, Snapshot};
use jni::{
    objects::{GlobalRef, JObject, JObjectArray, JString, JValue},
    sys::{jboolean, jstring},
    JNIEnv, JavaVM,
};
use std::{
    ffi::c_void,
    fs::File,
    os::fd::{FromRawFd, OwnedFd},
    panic::{catch_unwind, AssertUnwindSafe},
    sync::Mutex,
    sync::{Arc, OnceLock},
};

#[link(name = "avcodec")]
extern "C" {
    fn av_jni_set_java_vm(vm: *mut c_void, log: *mut c_void) -> i32;
    fn av_jni_set_android_app_ctx(ctx: *mut c_void, log: *mut c_void) -> i32;
}

// Commands may arrive on the main or serial command thread. Clone before JNI.
// The final drop runs on the serial command thread after the main owner retires.
static ACTIVE: Mutex<Option<Arc<Session>>> = Mutex::new(None);
struct Session {
    display: crate::viz::display::Display,
    engine: Engine,
    owner: GlobalRef,
    surface: Mutex<Option<GlobalRef>>,
}
const SNAPSHOT: &str =
    "(DDDZZZLjava/lang/String;Ljava/lang/String;IIZZLjava/lang/String;Ljava/lang/String;IIIJJJZZZZILjava/lang/String;Ljava/lang/String;)V";
type Result<T> = std::result::Result<T, Box<dyn std::error::Error>>;

fn session(env: &JNIEnv, owner: &JObject) -> Result<Arc<Session>> {
    let s = ACTIVE.lock().unwrap().clone().ok_or("no active engine")?;
    if !env.is_same_object(s.owner.as_obj(), owner)? {
        return Err("stale controller".into());
    }
    Ok(s)
}

fn boundary<T: Default>(mut env: JNIEnv, f: impl FnOnce(&mut JNIEnv) -> Result<T>) -> T {
    let result = catch_unwind(AssertUnwindSafe(|| f(&mut env)));
    match result {
        Err(_) => {
            if !env.exception_check().unwrap_or(true) {
                let _ = env.throw_new("java/lang/IllegalStateException", "Rust panic");
            }
            T::default()
        }
        Ok(result) => match result {
            Ok(v) => v,
            Err(e) => {
                if !env.exception_check().unwrap_or(true) {
                    let _ = env.throw_new("java/lang/IllegalStateException", e.to_string());
                }
                T::default()
            }
        },
    }
}

fn strings(env: &mut JNIEnv, values: JObjectArray) -> Result<Vec<String>> {
    (0..env.get_array_length(&values)?)
        .map(|i| {
            env.with_local_frame(4, |env| {
                let item = JString::from(env.get_object_array_element(&values, i)?);
                let s = env.get_string(&item)?.into();
                Ok(s)
            })
        })
        .collect()
}

struct Callback {
    vm: JavaVM,
    owner: GlobalRef,
}
impl Callback {
    fn open(&self, id: u64, epoch: u64) -> Option<(File, bool)> {
        let mut env = self.vm.attach_current_thread().ok()?;
        let fd = match env.call_method(
            self.owner.as_obj(),
            "openFd",
            "(JJ)J",
            &[JValue::Long(id as i64), JValue::Long(epoch as i64)],
        ) {
            Ok(v) => v.j().ok()?,
            Err(_) => {
                clear_exception(&mut env);
                return None;
            }
        };
        if fd < 0 {
            return None;
        }
        // detachFd transfers ownership exactly once; File owns the OwnedFd.
        Some((
            File::from(unsafe { OwnedFd::from_raw_fd(fd as i32) }),
            fd >> 32 == 0,
        ))
    }

    fn send(&self, event: Event, s: &Snapshot) {
        let Ok(mut env) = self.vm.attach_current_thread_permanently() else {
            return;
        };
        let result = env.with_local_frame(16, |env| -> jni::errors::Result<()> {
            if let Event::Reply { id, error } = event {
                env.call_method(
                    self.owner.as_obj(),
                    "onReply",
                    "(JI)V",
                    &[(id as i64).into(), error.into()],
                )?;
                return Ok(());
            }
            let (kind, reason, error) = match event {
                Event::AudioFormat => (18, 0, 0),
                Event::Output => (25, 0, 0),
                Event::Seeked => (21, 0, 0),
                Event::Idle => (26, 0, 0),
                Event::Started => (6, 0, 0),
                Event::Resync => (24, 0, 0),
                Event::Fatal => (-3, 0, -1),
                Event::Failed => (-2, 0, -13),
                Event::Loaded => (8, 0, 0),
                Event::Reclassified => (-1, 0, 0),
                Event::End { reason, error } => (7, reason, error),
                _ => (0, 0, 0),
            };
            let text = |v: Option<&str>| match v {
                Some(v) => env.new_string(v).map(JObject::from),
                None => Ok(JObject::null()),
            };
            let title = text(s.title.as_deref())?;
            let hw = text(s.hwdec.as_deref())?;
            let artist = text(s.artist.as_deref())?;
            let album = text(s.album.as_deref())?;
            let child = text(s.child.then_some(s.path.as_deref().unwrap_or("")))?;
            let fingerprint = text(s.fingerprint.as_deref())?;
            env.call_method(
                self.owner.as_obj(),
                "onSnapshot",
                SNAPSHOT,
                &[
                    s.time.into(),
                    s.duration.into(),
                    s.speed.into(),
                    s.paused.into(),
                    s.buffering.into(),
                    s.eof.into(),
                    (&title).into(),
                    (&hw).into(),
                    s.pos.into(),
                    s.count.into(),
                    s.audio.into(),
                    s.cover.into(),
                    (&artist).into(),
                    (&album).into(),
                    kind.into(),
                    reason.into(),
                    error.into(),
                    (s.tag as i64).into(),
                    (s.attempt as i64).into(),
                    s.entry.into(),
                    s.seekable.into(),
                    s.read_error.into(),
                    s.loaded.into(),
                    s.cancelled.into(),
                    s.inserted.into(),
                    (&child).into(),
                    (&fingerprint).into(),
                ],
            )?;
            Ok(())
        });
        if result.is_err() {
            clear_exception(&mut env);
        }
    }
}

fn clear_exception(env: &mut JNIEnv) {
    if env.exception_check().unwrap_or(false) {
        let _ = env.exception_clear();
    }
}

#[no_mangle]
pub extern "system" fn Java_dev_abner_allplay_NativeCore_nativeCreate(
    env: JNIEnv,
    owner: JObject,
    context: JObject,
    options: JObjectArray,
) -> jboolean {
    boundary(env, |env| {
        let class = env.get_object_class(&owner)?;
        env.get_method_id(&class, "openFd", "(JJ)J")?;
        env.get_method_id(&class, "onReply", "(JI)V")?;
        env.get_method_id(&class, "onSnapshot", SNAPSHOT)?;
        let vm = env.get_java_vm()?;
        // FFmpeg caches the application context for the lifetime of the process.
        static APP: OnceLock<GlobalRef> = OnceLock::new();
        let _ = APP.set(env.new_global_ref(context)?);
        unsafe {
            if av_jni_set_java_vm(vm.get_java_vm_pointer().cast(), std::ptr::null_mut()) < 0
                || av_jni_set_android_app_ctx(
                    APP.get().unwrap().as_obj().as_raw().cast(),
                    std::ptr::null_mut(),
                ) < 0
            {
                return Err("FFmpeg Android JNI setup failed".into());
            }
        }
        let args = strings(env, options)?;
        let options: Vec<_> = args
            .as_chunks::<2>()
            .0
            .iter()
            .map(|a| (a[0].as_str(), a[1].as_str()))
            .collect();
        let owner = env.new_global_ref(owner)?;
        let cb = Arc::new(Callback {
            vm,
            owner: owner.clone(),
        });
        let stream = cb.clone();
        let engine = Engine::with_epoch(
            &options,
            move |id, epoch| stream.open(id, epoch),
            move |event, s| cb.send(event, s),
        )?;
        let s = Arc::new(Session {
            display: Default::default(),
            engine,
            owner,
            surface: Mutex::new(None),
        });
        let mut slot = ACTIVE.lock().unwrap();
        if slot.is_some() {
            return Err("engine already active".into());
        }
        *slot = Some(s);
        Ok(1)
    })
}

#[no_mangle]
pub extern "system" fn Java_dev_abner_allplay_NativeCore_destroy(env: JNIEnv, owner: JObject) {
    boundary(env, |env| {
        let active = session(env, &owner)?;
        let retired = {
            let mut slot = ACTIVE.lock().unwrap();
            if !slot.as_ref().is_some_and(|s| Arc::ptr_eq(s, &active)) {
                return Err("engine changed".into());
            }
            slot.take()
        };
        drop(retired);
        drop(active);
        Ok(())
    })
}

#[no_mangle]
pub extern "system" fn Java_dev_abner_allplay_NativeCore_surface(
    env: JNIEnv,
    owner: JObject,
    surface: JObject,
) {
    boundary(env, |env| {
        let s = session(env, &owner)?;
        let reference = if surface.is_null() {
            None
        } else {
            Some(env.new_global_ref(surface)?)
        };
        s.engine
            .window(reference.as_ref().map_or(0, |r| r.as_obj().as_raw() as i64))?;
        let old = std::mem::replace(&mut *s.surface.lock().unwrap(), reference);
        drop(old);
        Ok(())
    })
}

#[no_mangle]
pub extern "system" fn Java_dev_abner_allplay_NativeCore_getPropertyString(
    env: JNIEnv,
    owner: JObject,
    key: JString,
) -> jstring {
    boundary(env, |env| {
        let s = session(env, &owner)?;
        let key: String = env.get_string(&key)?.into();
        match s.engine.get(&key) {
            Some(v) => Ok(env.new_string(v)?.into_raw()),
            None => Ok(std::ptr::null_mut()),
        }
    })
}

fn read_sound(env: &JNIEnv, array: jni::objects::JIntArray) -> Result<crate::audio::Sound> {
    let mut a = [0; 13];
    env.get_int_array_region(array, 0, &mut a)?;
    Ok(crate::audio::Sound {
        gains: std::array::from_fn(|i| a[i].clamp(-12, 12)),
        night: a[10] != 0,
        replay_db: a[11] as f64 / 100.,
        rate: a[12].max(1) as u32,
    })
}

#[no_mangle]
pub extern "system" fn Java_dev_abner_allplay_NativeCore_configureDecoders(
    env: JNIEnv,
    owner: JObject,
    rows: JString,
    failures: JString,
) {
    boundary(env, |env| {
        let rows: String = env.get_string(&rows)?.into();
        let failures: String = env.get_string(&failures)?.into();
        session(env, &owner)?.engine.capabilities(&rows, &failures);
        Ok(())
    })
}
#[no_mangle]
pub extern "system" fn Java_dev_abner_allplay_NativeCore_checkVideo(
    env: JNIEnv,
    owner: JObject,
    attempt: i64,
    entry: i64,
    now: i64,
    high: jboolean,
    reset: jboolean,
) -> i32 {
    boundary(env, |env| {
        Ok(session(env, &owner)?.engine.check_video(
            attempt as u64,
            entry,
            now as u64,
            high != 0,
            reset != 0,
        ))
    })
}
#[no_mangle]
pub extern "system" fn Java_dev_abner_allplay_NativeCore_decoderCache(
    env: JNIEnv,
    owner: JObject,
) -> jstring {
    boundary(env, |env| {
        Ok(env
            .new_string(session(env, &owner)?.engine.decoder_cache())?
            .into_raw())
    })
}
#[no_mangle]
pub extern "system" fn Java_dev_abner_allplay_NativeCore_decoderReason(
    env: JNIEnv,
    owner: JObject,
) -> i32 {
    boundary(env, |env| Ok(session(env, &owner)?.engine.decoder_reason()))
}
#[cfg(feature = "regression")]
#[no_mangle]
pub extern "system" fn Java_dev_abner_allplay_Regression_switchTime(
    env: JNIEnv,
    _test: JObject,
    owner: JObject,
) -> i64 {
    boundary(env, |env| Ok(session(env, &owner)?.engine.switched()))
}

#[cfg(feature = "regression")]
#[no_mangle]
pub extern "system" fn Java_dev_abner_allplay_Regression_forceDecoder(
    env: JNIEnv,
    _test: JObject,
    owner: JObject,
    mode: i32,
) {
    boundary(env, |env| {
        session(env, &owner)?.engine.force_decoder(mode);
        Ok(())
    })
}

#[no_mangle]
pub extern "system" fn Java_dev_abner_allplay_NativeCore_soundRate(
    env: JNIEnv,
    owner: JObject,
) -> i32 {
    boundary(env, |env| {
        Ok(session(env, &owner)?.engine.sound_rate() as i32)
    })
}

#[no_mangle]
pub extern "system" fn Java_dev_abner_allplay_NativeCore_nextSound(
    env: JNIEnv,
    owner: JObject,
    array: jni::objects::JIntArray,
    mode: i32,
) {
    boundary(env, |env| {
        session(env, &owner)?
            .engine
            .next_sound(read_sound(env, array)?, mode);
        Ok(())
    })
}

#[no_mangle]
pub extern "system" fn Java_dev_abner_allplay_NativeCore_adoptSound(
    env: JNIEnv,
    owner: JObject,
    graph: JString,
    extract: jboolean,
) -> jboolean {
    boundary(env, |env| {
        let player = session(env, &owner)?;
        let graph: String = env.get_string(&graph)?.into();
        let ok = player.engine.adopt_sound(&graph, extract != 0);
        if ok {
            player.display.input(player.engine.signal_input());
        }
        Ok(ok as jboolean)
    })
}

#[no_mangle]
pub extern "system" fn Java_dev_abner_allplay_NativeCore_sound(
    env: JNIEnv,
    owner: JObject,
    before: jni::objects::JIntArray,
    after: jni::objects::JIntArray,
) -> jstring {
    boundary(env, |env| {
        let player = session(env, &owner)?;
        let new = read_sound(env, after)?;
        if !before.is_null()
            && !new.tune(&read_sound(env, before)?, |args| {
                player.engine.command(args).is_ok()
            })
        {
            return Ok(std::ptr::null_mut());
        }
        Ok(env.new_string(new.graph())?.into_raw())
    })
}

#[no_mangle]
pub extern "system" fn Java_dev_abner_allplay_NativeCore_audioFilters(
    env: JNIEnv,
    owner: JObject,
    eq: JString,
    extract: jboolean,
) -> jboolean {
    boundary(env, |env| {
        let player = session(env, &owner)?;
        let eq: String = env.get_string(&eq)?.into();
        let ok = player.engine.audio_filters(&eq, extract != 0).is_ok();
        player.display.input(player.engine.signal_input());
        Ok(ok as jboolean)
    })
}

#[no_mangle]
pub extern "system" fn Java_dev_abner_allplay_NativeCore_signalCount(
    env: JNIEnv,
    owner: JObject,
) -> i64 {
    boundary(env, |env| {
        Ok(session(env, &owner)?.engine.signal_count() as i64)
    })
}

#[no_mangle]
pub extern "system" fn Java_dev_abner_allplay_NativeCore_set(
    env: JNIEnv,
    owner: JObject,
    key: JString,
    value: JString,
    option: jboolean,
) -> jboolean {
    boundary(env, |env| {
        let s = session(env, &owner)?;
        let key: String = env.get_string(&key)?.into();
        let value: String = env.get_string(&value)?.into();
        let result = if option != 0 {
            s.engine.option(&key, &value)
        } else {
            s.engine.set(&key, &value)
        };
        Ok(result.is_ok() as jboolean)
    })
}

#[no_mangle]
pub extern "system" fn Java_dev_abner_allplay_NativeCore_runCommand(
    env: JNIEnv,
    owner: JObject,
    tag: i64,
    cmd: JObjectArray,
) -> jstring {
    boundary(env, |env| {
        let s = session(env, &owner)?;
        let args = strings(env, cmd)?;
        match s.engine.tagged(
            tag as u64,
            &args.iter().map(String::as_str).collect::<Vec<_>>(),
        ) {
            Ok(()) => Ok(std::ptr::null_mut()),
            Err(e) => Ok(env.new_string(e)?.into_raw()),
        }
    })
}

#[no_mangle]
pub extern "system" fn Java_dev_abner_allplay_NativeCore_playlistRows(
    env: JNIEnv,
    owner: JObject,
) -> jni::sys::jobjectArray {
    boundary(env, |env| {
        let rows = session(env, &owner)?.engine.playlist_snapshot();
        let out =
            env.new_object_array((rows.len() * 3) as i32, "java/lang/String", JObject::null())?;
        for (i, (entry, tag, path)) in rows.into_iter().enumerate() {
            for (j, text) in [entry.to_string(), tag.to_string(), path]
                .into_iter()
                .enumerate()
            {
                let s = env.new_string(text)?;
                env.set_object_array_element(&out, (3 * i + j) as i32, &s)?;
                env.delete_local_ref(s)?;
            }
        }
        Ok(out.into_raw())
    })
}

#[no_mangle]
pub extern "system" fn Java_dev_abner_allplay_NativeCore_naturalOrder(
    env: JNIEnv,
    _class: JObject,
    names: JObjectArray,
) -> jni::sys::jintArray {
    boundary(env, |env| {
        let names = strings(env, names)?;
        let order = crate::playlist::order(&names.iter().map(String::as_str).collect::<Vec<_>>());
        let array = env.new_int_array(order.len() as i32)?;
        env.set_int_array_region(&array, 0, &order)?;
        Ok(array.into_raw())
    })
}

#[no_mangle]
pub extern "system" fn Java_dev_abner_allplay_NativeCore_matchSubtitles(
    env: JNIEnv,
    _class: JObject,
    video: JString,
    count: i32,
    ids: jni::objects::JLongArray,
    names: JObjectArray,
    dirs: JObjectArray,
    sizes: jni::objects::JLongArray,
    mimes: JObjectArray,
    preferred: JObjectArray,
) -> jni::sys::jobjectArray {
    boundary(env, |env| {
        let video: String = env.get_string(&video)?.into();
        let (names, dirs, mimes, prefs) = (
            strings(env, names)?,
            strings(env, dirs)?,
            strings(env, mimes)?,
            strings(env, preferred)?,
        );
        let n = names.len();
        if [
            dirs.len(),
            mimes.len(),
            env.get_array_length(&ids)? as usize,
            env.get_array_length(&sizes)? as usize,
        ]
        .iter()
        .any(|&len| len != n)
        {
            return Err("inconsistent subtitle columns".into());
        }
        let (mut id, mut size) = (vec![0; n], vec![0; n]);
        env.get_long_array_region(ids, 0, &mut id)?;
        env.get_long_array_region(sizes, 0, &mut size)?;
        let items = (0..n)
            .map(|i| crate::subs::Candidate {
                id: id[i],
                name: &names[i],
                dir: &dirs[i],
                size: size[i],
                mime: &mimes[i],
            })
            .collect::<Vec<_>>();
        let tracks = crate::subs::matches(
            &video,
            count,
            &items,
            &prefs.iter().map(String::as_str).collect::<Vec<_>>(),
        );
        // Invoked by Java, so FindClass uses the application's class loader.
        let class = env.find_class("dev/abner/allplay/NativeCore$SubtitleMatch")?;
        let out = env.new_object_array(tracks.len() as i32, &class, JObject::null())?;
        for (i, t) in tracks.iter().enumerate() {
            env.with_local_frame(8,|env|->jni::errors::Result<()>{
                let lang=env.new_string(&t.lang)?;
                let flags=env.new_string(&t.flags)?;
                let format=env.new_string(t.format)?;
                let title=env.new_string(&t.title)?;
                let row=env.new_object(&class,"(JJLjava/lang/String;Ljava/lang/String;Ljava/lang/String;ZLjava/lang/String;)V",
                    &[t.id.into(),t.pair.unwrap_or(-1).into(),(&lang).into(),(&flags).into(),(&format).into(),t.secondary.into(),(&title).into()])?;
                env.set_object_array_element(&out,i as i32,&row)
            })?;
        }
        Ok(out.into_raw())
    })
}

#[no_mangle]
pub extern "system" fn Java_dev_abner_allplay_NativeCore_positionFor(
    env: JNIEnv,
    owner: JObject,
    attempt: i64,
    entry: i64,
) -> i32 {
    boundary(env, |env| {
        Ok(session(env, &owner)?
            .engine
            .position_for(attempt as u64, entry))
    })
}

#[no_mangle]
pub extern "system" fn Java_dev_abner_allplay_NativeCore_isCurrent(
    env: JNIEnv,
    owner: JObject,
    attempt: i64,
    entry: i64,
) -> jboolean {
    boundary(env, |env| {
        Ok(session(env, &owner)?
            .engine
            .is_current(attempt as u64, entry) as jboolean)
    })
}

#[no_mangle]
pub extern "system" fn Java_dev_abner_allplay_NativeCore_selectTrack(
    env: JNIEnv,
    owner: JObject,
    attempt: i64,
    entry: i64,
    secondary: jboolean,
    id: JString,
) -> jboolean {
    boundary(env, |env| {
        let s = session(env, &owner)?;
        let id: String = env.get_string(&id)?.into();
        Ok(s.engine
            .select_sub(attempt as u64, entry, secondary != 0, &id) as jboolean)
    })
}

#[no_mangle]
pub extern "system" fn Java_dev_abner_allplay_NativeCore_submitSubtitle(
    env: JNIEnv,
    owner: JObject,
    tag: i64,
    pair: i64,
    attempt: i64,
    entry: i64,
    name: JString,
    lang: JString,
    title: JString,
    cache: JString,
    encoding: JString,
) -> i32 {
    boundary(env, |env| {
        let name: String = env.get_string(&name)?.into();
        let lang: String = env.get_string(&lang)?.into();
        let title: String = env.get_string(&title)?.into();
        let cache: String = env.get_string(&cache)?.into();
        let mut job = match session(env, &owner) {
            Ok(s) => s.engine.subtitle_job(attempt as u64, entry),
            Err(_) => return Ok(crate::subs::CHANGED),
        };
        // No strong Session reference while opening or decoding a provider.
        job.encoding = env.get_string(&encoding)?.into();
        let ready = match job.prepare(
            tag as u64,
            (pair > 0).then_some(pair as u64),
            &name,
            &lang,
            &title,
            std::path::Path::new(&cache),
        ) {
            Ok(r) => r,
            Err(code) => return Ok(code),
        };
        let Ok(s) = session(env, &owner) else {
            return Ok(crate::subs::CHANGED);
        };
        Ok(s.engine.attach(tag as u64, ready).err().unwrap_or(0))
    })
}

#[no_mangle]
pub extern "system" fn Java_dev_abner_allplay_NativeCore_cancelIo(
    env: JNIEnv,
    owner: JObject,
) -> i64 {
    boundary(env, |env| {
        Ok(session(env, &owner)?.engine.cancel_io() as i64)
    })
}

#[no_mangle]
pub extern "system" fn Java_dev_abner_allplay_NativeCore_sceneConfig(
    env: JNIEnv,
    owner: JObject,
    track: i64,
    scene: i32,
    step: i32,
    calm: jboolean,
    offset: i32,
    auto: i32,
    paused: jboolean,
    trace: jboolean,
) {
    boundary(env, |env| {
        let player = session(env, &owner)?;
        player.display.configure(
            crate::viz::display::Config {
                track,
                scene: scene.clamp(0, 5) as usize,
                step: step.clamp(0, 4) as usize,
                calm: calm != 0,
                offset: offset.clamp(-300, 300),
                auto,
                paused: paused != 0,
            },
            trace != 0,
        );
        Ok(())
    })
}
#[no_mangle]
pub extern "system" fn Java_dev_abner_allplay_NativeCore_sceneWindow(
    env: JNIEnv,
    owner: JObject,
    surface: JObject,
    w: i32,
    h: i32,
) -> i64 {
    boundary(env, |env| {
        let player = session(env, &owner)?;
        if surface.is_null() {
            player.display.detach();
            return Ok(1);
        }
        if w <= 0 || h <= 0 || w.min(h) > 720 {
            return Ok(0);
        }
        if let Some(window) = unsafe {
            crate::viz::gl::Window::acquire(
                env.get_native_interface().cast(),
                surface.as_raw().cast(),
            )
        } {
            return Ok(player.display.window(window, w, h) as i64);
        }
        Ok(0)
    })
}
#[no_mangle]
pub extern "system" fn Java_dev_abner_allplay_NativeCore_sceneArt(
    env: JNIEnv,
    owner: JObject,
    track: i64,
    pixels: jni::objects::JIntArray,
) {
    boundary(env, |env| {
        let player = session(env, &owner)?;
        let mut data = vec![0; 512 * 512];
        env.get_int_array_region(&pixels, 0, &mut data)?;
        let rgba = data
            .into_iter()
            .map(|v| {
                let [a, r, g, b] = v.to_be_bytes();
                u32::from_ne_bytes([r, g, b, a])
            })
            .collect();
        player.display.art(track, rgba);
        Ok(())
    })
}
#[no_mangle]
pub extern "system" fn Java_dev_abner_allplay_NativeCore_sceneStatus(
    env: JNIEnv,
    owner: JObject,
    out: jni::objects::JLongArray,
) {
    boundary(env, |env| {
        let status = session(env, &owner)?.display.status();
        env.set_long_array_region(&out, 0, &status)?;
        Ok(())
    })
}

#[cfg(feature = "regression")]
#[no_mangle]
pub extern "system" fn Java_dev_abner_allplay_Regression_useFull(
    env: JNIEnv,
    _this: JObject,
    full: jboolean,
) {
    boundary(env, |_| {
        crate::viz::FULL.store(full != 0, std::sync::atomic::Ordering::Relaxed);
        Ok(())
    })
}

#[cfg(feature = "regression")]
#[no_mangle]
pub extern "system" fn Java_dev_abner_allplay_Regression_signalRows(
    env: JNIEnv,
    _this: JObject,
    owner: JObject,
) -> jni::sys::jdoubleArray {
    boundary(env, |env| {
        let rows = session(env, &owner)?.engine.signal_rows();
        let values = rows.as_flattened();
        let array = env.new_double_array(values.len() as i32)?;
        env.set_double_array_region(&array, 0, values)?;
        Ok(array.into_raw())
    })
}

#[no_mangle]
pub extern "system" fn Java_dev_abner_allplay_NativeCore_surfaceFormat(
    env: JNIEnv,
    _owner: JObject,
    surface: JObject,
) -> i32 {
    boundary(env, |env| {
        let window = unsafe {
            crate::viz::gl::Window::acquire(
                env.get_native_interface().cast(),
                surface.as_raw().cast(),
            )
        };
        Ok(window.map_or(0, |w| w.format()))
    })
}

// The synchronous caller keeps each ParcelFileDescriptor open until return.
#[no_mangle]
pub extern "system" fn Java_dev_abner_allplay_MediaFiles_candidates(
    env: JNIEnv,
    _class: JObject,
    sizes: jni::objects::JLongArray,
) -> jni::sys::jintArray {
    boundary(env, |env| {
        let mut input = vec![0; env.get_array_length(&sizes)? as usize];
        env.get_long_array_region(&sizes, 0, &mut input)?;
        let order = crate::duplicates::candidates(&input);
        let array = env.new_int_array(order.len() as i32)?;
        env.set_int_array_region(&array, 0, &order)?;
        Ok(array.into_raw())
    })
}
#[no_mangle]
pub extern "system" fn Java_dev_abner_allplay_MediaFiles_edges(
    env: JNIEnv,
    _class: JObject,
    fd: i32,
    len: i64,
) -> i64 {
    boundary(env, |_| {
        let file = std::mem::ManuallyDrop::new(unsafe { File::from_raw_fd(fd) });
        Ok(crate::duplicates::edges(&file, len as u64)? as i64)
    })
}
#[no_mangle]
pub extern "system" fn Java_dev_abner_allplay_MediaFiles_equal(
    env: JNIEnv,
    _class: JObject,
    fd: i32,
    other: i32,
    len: i64,
    cancel: JObject,
) -> jboolean {
    boundary(env, |env| {
        let a = std::mem::ManuallyDrop::new(unsafe { File::from_raw_fd(fd) });
        let b = std::mem::ManuallyDrop::new(unsafe { File::from_raw_fd(other) });
        Ok(crate::duplicates::equal(&a, &b, len as u64, || {
            env.call_method(&cancel, "isCanceled", "()Z", &[])
                .and_then(|v| v.z())
                .unwrap_or(true)
        }) as jboolean)
    })
}
