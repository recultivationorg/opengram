//! The Rust part of libtmessages as one static library. It has no code of its own: linking the crates here puts
//! their `#[no_mangle]` C APIs (tlottie_*, tinyasr_*, tinylid_*, mt_*)
//! into the archive, with a single copy of the standard library under all of them.

extern crate mtproto_engine_ffi;
extern crate tinyasr;
extern crate tinylid;
extern crate tlottie;
