//! Work on guest files that may panic or kill the process (icons), kept
//! from taking TAWC down more than needed. Plain std so it is
//! host-testable: `rustc --edition 2021 --test compositor/src/contained.rs`.

use std::cell::Cell;
use std::io::ErrorKind;
use std::panic::{catch_unwind, AssertUnwindSafe};
use std::path::{Path, PathBuf};
use std::sync::{Mutex, PoisonError};

thread_local! {
    static CATCHING: Cell<bool> = const { Cell::new(false) };
}

/// Whether a panic on this thread ends in [`catch`]. The panic hook
/// (`init_native_logging`) runs before unwinding starts and aborts the
/// process on any other thread of ours, so it has to ask.
pub fn catching() -> bool {
    CATCHING.try_with(Cell::get).unwrap_or(false)
}

/// Run `f`; `None` if it panics. `f` must not leave shared state half
/// changed.
pub fn catch<T>(f: impl FnOnce() -> Option<T>) -> Option<T> {
    let outer = CATCHING.replace(true);
    let result = catch_unwind(AssertUnwindSafe(f));
    CATCHING.set(outer);
    result.ok().flatten()
}

/// Like [`catch`], on a thread of its own with room for `f` to recurse.
/// The stack is only reserved; memory is used as deep as `f` goes.
pub fn catch_deep<T: Send>(f: impl FnOnce() -> Option<T> + Send) -> Option<T> {
    std::thread::scope(|scope| {
        let thread = std::thread::Builder::new().name("tawc-icon".into()).stack_size(DEEP_STACK);
        thread.spawn_scoped(scope, || catch(f)).ok()?.join().ok().flatten()
    })
}

const DEEP_STACK: usize = 64 << 20;

/// Whether elements in `xml` are nested deeper than `limit`. The XML
/// parser recurses per level, so this has to be known before it runs.
/// Counts elements in entity values too; broken XML may give either answer.
pub fn nested_deeper_than(xml: &[u8], limit: usize) -> bool {
    let after = |from: usize, end: &[u8]| {
        xml[from..].windows(end.len()).position(|w| w == end).map_or(xml.len(), |n| from + n + end.len())
    };
    let (mut at, mut depth) = (0, 0usize);
    while let Some(n) = xml[at..].iter().position(|&b| b == b'<') {
        at += n + 1;
        let rest = &xml[at..];
        if rest.starts_with(b"!--") {
            at = after(at + 3, b"-->");
        } else if rest.starts_with(b"![CDATA[") {
            at = after(at, b"]]>");
        } else if rest.starts_with(b"/") {
            depth = depth.saturating_sub(1);
        } else if !rest.starts_with(b"!") && !rest.starts_with(b"?") {
            let (mut quote, mut last) = (None, b' ');
            while let Some(&b) = xml.get(at) {
                match quote {
                    Some(q) if b == q => quote = None,
                    Some(_) => {}
                    None if b == b'"' || b == b'\'' => quote = Some(b),
                    None if b == b'>' => break,
                    None => {}
                }
                last = b;
                at += 1;
            }
            if last != b'/' {
                depth += 1;
                if depth > limit {
                    return true;
                }
            }
        }
    }
    false
}

/// One try at something that may kill the process (a stack overflow can't
/// be caught), with a marker file that outlives it. The marker is there
/// while the try runs and stays, empty, if it fails. One with a number in
/// it is from a process that died during the try. That may have been
/// Android ending the app, so there is a second try, but no third.
pub struct Attempt {
    marker: PathBuf,
}

/// Markers of the tries running now, in this process.
static RUNNING: Mutex<Vec<PathBuf>> = Mutex::new(Vec::new());

impl Attempt {
    /// `None`: it failed before, or the marker can't be written.
    pub fn start(marker: &Path) -> Option<Self> {
        let mut running = RUNNING.lock().unwrap_or_else(PoisonError::into_inner);
        // The marker of a try on another thread says nothing yet.
        if !running.iter().any(|m| m == marker) {
            let tries = match std::fs::read(marker) {
                Err(e) if e.kind() == ErrorKind::NotFound => "1",
                Ok(text) if text == b"1" => "2",
                _ => return None,
            };
            std::fs::write(marker, tries).ok()?;
        }
        running.push(marker.into());
        Some(Self { marker: marker.into() })
    }

    pub fn finish(self, worked: bool) {
        let mut running = RUNNING.lock().unwrap_or_else(PoisonError::into_inner);
        if let Some(i) = running.iter().position(|m| *m == self.marker) {
            running.swap_remove(i);
        }
        let _ = if worked { std::fs::remove_file(&self.marker) } else { std::fs::write(&self.marker, "") };
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::sync::atomic::{AtomicU32, Ordering};

    #[test]
    fn only_a_caught_panic_is_survivable() {
        /// Panics the app's hook would have aborted the process for.
        static FATAL: AtomicU32 = AtomicU32::new(0);
        let others = std::panic::take_hook();
        std::panic::set_hook(Box::new(move |info| match info.payload().downcast_ref::<&str>() {
            Some(&("bad icon" | "inner")) if catching() => {}
            Some(&("bad icon" | "inner" | "not contained")) => {
                FATAL.fetch_add(1, Ordering::SeqCst);
            }
            _ => others(info),
        }));
        assert_eq!(catch(|| Some(1)), Some(1));
        assert_eq!(catch(|| None::<u8>), None);
        assert_eq!(catch(|| -> Option<u8> { panic!("bad icon") }), None);
        // One inside the other: the outer one still holds after the inner.
        let nested = catch(|| {
            catch(|| -> Option<u8> { panic!("inner") });
            assert!(catching());
            Some(2)
        });
        assert_eq!(nested, Some(2));
        assert!(!catching());
        assert_eq!(FATAL.load(Ordering::SeqCst), 0);
        // Outside, and on another thread meanwhile, the hook would abort.
        let _ = catch(|| {
            let _ = std::thread::spawn(|| panic!("not contained")).join();
            Some(())
        });
        let _ = catch_unwind(|| panic!("not contained"));
        assert_eq!(FATAL.load(Ordering::SeqCst), 2);
    }

    #[test]
    fn deep_recursion_has_room() {
        fn down(n: u32) -> u32 {
            let pad = std::hint::black_box([n; 256]);
            if n == 0 { 0 } else { down(n - 1) + pad[0].min(1) }
        }
        assert_eq!(catch_deep(|| Some(down(20_000))), Some(20_000));
        assert_eq!(catch_deep(|| None::<u8>), None);
    }

    #[test]
    fn nesting_is_counted() {
        let nest = |n: usize| [b"<g a='>'>".repeat(n), b"</g>".repeat(n)].concat();
        assert!(!nested_deeper_than(&nest(5), 5));
        assert!(nested_deeper_than(&nest(6), 5));
        assert!(!nested_deeper_than(&nest(5).repeat(9), 5));
        assert!(!nested_deeper_than(&b"<a/><b c=\"/\"></b><d />".repeat(9), 1));
        assert!(nested_deeper_than(b"<a><b c=\"/\">", 1));
        let other = b"<?xml version='1.0'?><!DOCTYPE svg><!-- <a><b><c> --><![CDATA[<a><b><c>]]><svg>";
        assert!(!nested_deeper_than(other, 1));
        assert!(nested_deeper_than(b"<!ENTITY e \"<g><g>\">", 1));
        for cut in 0..other.len() {
            nested_deeper_than(&other[..cut], 1);
        }
        for odd in [&b"<"[..], b"<!--", b"<![CDATA[", b"<a b='", b""] {
            assert!(!nested_deeper_than(odd, 1));
        }
    }

    fn marker(name: &str) -> PathBuf {
        let path = std::env::current_dir().unwrap().join(format!("contained-{}-{name}.fail", std::process::id()));
        let _ = std::fs::remove_file(&path);
        path
    }

    #[test]
    fn marker_stays_only_after_a_failure() {
        let m = marker("plain");
        let attempt = Attempt::start(&m).unwrap();
        assert!(m.exists());
        attempt.finish(true);
        assert!(!m.exists());
        Attempt::start(&m).unwrap().finish(false);
        assert_eq!(std::fs::read(&m).unwrap(), b"");
        assert!(Attempt::start(&m).is_none());
        std::fs::remove_file(&m).unwrap();
    }

    #[test]
    fn a_process_that_dies_twice_ends_it() {
        let m = marker("died");
        let died = |m: &Path| RUNNING.lock().unwrap().retain(|r| r != m);
        assert!(Attempt::start(&m).is_some());
        died(&m);
        assert!(Attempt::start(&m).is_some());
        died(&m);
        assert!(Attempt::start(&m).is_none());
        std::fs::remove_file(&m).unwrap();
    }

    #[test]
    fn two_threads_at_the_same_icon() {
        let m = marker("shared");
        let (a, b) = (Attempt::start(&m).unwrap(), Attempt::start(&m).unwrap());
        assert_eq!(std::fs::read(&m).unwrap(), b"1");
        a.finish(true);
        assert!(!m.exists());
        b.finish(true);
        assert!(Attempt::start(&m).is_some());
        std::fs::remove_file(&m).unwrap();
    }

    #[test]
    fn no_directory_no_try() {
        assert!(Attempt::start(Path::new("/nonexistent/x.fail")).is_none());
    }
}
