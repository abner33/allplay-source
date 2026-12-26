//! Subset of mpv/client.h and mpv/stream_cb.h. Both targets are 64-bit.
use std::ffi::{c_char, c_void};

pub type Handle = *mut c_void;
pub const STRING: i32 = 1;
pub const FLAG: i32 = 3;
pub const INT64: i32 = 4;
pub const DOUBLE: i32 = 5;
pub const NODE: i32 = 6;
pub const NODE_ARRAY: i32 = 7;
pub const NODE_MAP: i32 = 8;
pub const SHUTDOWN: i32 = 1;
pub const LOG_MESSAGE: i32 = 2;

#[repr(C)]
pub struct LogMessage {
    pub prefix: *const c_char,
    pub level: *const c_char,
    pub text: *const c_char,
    pub log_level: i32,
}
pub const END_FILE: i32 = 7;
pub const FILE_LOADED: i32 = 8;
pub const PROPERTY_CHANGE: i32 = 22;
pub const HOOK: i32 = 25;

#[repr(C)]
pub struct Hook {
    pub name: *const c_char,
    pub id: u64,
}

#[repr(C)]
pub struct MpvEvent {
    pub id: i32,
    pub error: i32,
    pub userdata: u64,
    pub data: *mut c_void,
}

#[repr(C)]
pub struct Property {
    pub name: *const c_char,
    pub format: i32,
    pub data: *mut c_void,
}

#[repr(C)]
pub struct EndFile {
    pub reason: i32,
    pub error: i32,
    pub entry_id: i64,
    pub insert_id: i64,
    pub num_entries: i32,
}

#[repr(C)]
pub struct StreamInfo {
    pub cookie: *mut c_void,
    pub read: unsafe extern "C" fn(*mut c_void, *mut c_char, u64) -> i64,
    pub seek: Option<unsafe extern "C" fn(*mut c_void, i64) -> i64>,
    pub size: Option<unsafe extern "C" fn(*mut c_void) -> i64>,
    pub close: unsafe extern "C" fn(*mut c_void),
    pub cancel: unsafe extern "C" fn(*mut c_void),
}

#[repr(C)]
pub union Value {
    pub flag: i32,
    pub string: *const c_char,
    pub integer: i64,
    pub list: *mut NodeList,
}
#[repr(C)]
pub struct Node {
    pub value: Value,
    pub format: i32,
}
#[repr(C)]
pub struct NodeList {
    pub num: i32,
    pub values: *mut Node,
    pub keys: *mut *mut c_char,
}

#[cfg_attr(windows, link(name = "libmpv-2", kind = "raw-dylib"))]
#[cfg_attr(not(windows), link(name = "mpv"))]
extern "C" {
    pub fn mpv_create() -> Handle;
    pub fn mpv_create_client(h: Handle, name: *const c_char) -> Handle;
    pub fn mpv_destroy(h: Handle);
    pub fn mpv_request_log_messages(h: Handle, level: *const c_char) -> i32;
    pub fn mpv_initialize(h: Handle) -> i32;
    pub fn mpv_terminate_destroy(h: Handle);
    pub fn mpv_set_option_string(h: Handle, key: *const c_char, val: *const c_char) -> i32;
    #[cfg(target_os = "android")]
    pub fn mpv_set_option(h: Handle, key: *const c_char, format: i32, val: *mut c_void) -> i32;
    pub fn mpv_set_property_string(h: Handle, key: *const c_char, val: *const c_char) -> i32;
    pub fn mpv_get_property(h: Handle, key: *const c_char, format: i32, out: *mut c_void) -> i32;
    pub fn mpv_get_property_string(h: Handle, key: *const c_char) -> *mut c_char;
    pub fn mpv_free(ptr: *mut c_void);
    pub fn mpv_command_ret(h: Handle, args: *const *const c_char, result: *mut Node) -> i32;
    pub fn mpv_free_node_contents(node: *mut Node);
    pub fn mpv_command_async(h: Handle, id: u64, args: *const *const c_char) -> i32;
    pub fn mpv_abort_async_command(h: Handle, id: u64);
    pub fn mpv_command(h: Handle, args: *const *const c_char) -> i32;
    pub fn mpv_observe_property(h: Handle, id: u64, key: *const c_char, format: i32) -> i32;
    pub fn mpv_wait_event(h: Handle, timeout: f64) -> *const MpvEvent;
    pub fn mpv_hook_add(h: Handle, userdata: u64, name: *const c_char, priority: i32) -> i32;
    pub fn mpv_hook_continue(h: Handle, id: u64) -> i32;
    pub fn mpv_wakeup(h: Handle);
    pub fn mpv_error_string(code: i32) -> *const c_char;
    pub fn mpv_stream_cb_add_ro(
        h: Handle,
        protocol: *const c_char,
        data: *mut c_void,
        open: unsafe extern "C" fn(*mut c_void, *mut c_char, *mut StreamInfo) -> i32,
    ) -> i32;
}

const _: () = {
    use std::mem::{offset_of, size_of};
    assert!(size_of::<Hook>() == 16 && offset_of!(Hook, id) == 8);
    assert!(size_of::<MpvEvent>() == 24 && offset_of!(MpvEvent, data) == 16);
    assert!(size_of::<Property>() == 24 && offset_of!(Property, data) == 16);
    assert!(size_of::<EndFile>() == 32 && offset_of!(EndFile, entry_id) == 8);
    assert!(size_of::<StreamInfo>() == 48 && offset_of!(StreamInfo, cancel) == 40);
};
