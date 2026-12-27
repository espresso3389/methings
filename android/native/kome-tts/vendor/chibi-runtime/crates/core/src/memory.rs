//! The heap, counted, and the place a page writes a model file into.
use std::alloc::{GlobalAlloc, Layout, System, alloc};
use std::cell::Cell;
use std::sync::atomic::{AtomicUsize, Ordering};

struct Counting;

static LIVE: AtomicUsize = AtomicUsize::new(0);
static PEAK: AtomicUsize = AtomicUsize::new(0);

fn grew(size: usize) {
    let now = LIVE.fetch_add(size, Ordering::Relaxed) + size;
    PEAK.fetch_max(now, Ordering::Relaxed);
}

unsafe impl GlobalAlloc for Counting {
    unsafe fn alloc(&self, layout: Layout) -> *mut u8 {
        let p = unsafe { System.alloc(layout) };
        if !p.is_null() {
            grew(layout.size());
        }
        p
    }

    unsafe fn alloc_zeroed(&self, layout: Layout) -> *mut u8 {
        let p = unsafe { System.alloc_zeroed(layout) };
        if !p.is_null() {
            grew(layout.size());
        }
        p
    }

    unsafe fn dealloc(&self, ptr: *mut u8, layout: Layout) {
        unsafe { System.dealloc(ptr, layout) };
        LIVE.fetch_sub(layout.size(), Ordering::Relaxed);
    }

    unsafe fn realloc(&self, ptr: *mut u8, layout: Layout, new_size: usize) -> *mut u8 {
        let p = unsafe { System.realloc(ptr, layout, new_size) };
        if !p.is_null() {
            LIVE.fetch_sub(layout.size(), Ordering::Relaxed);
            grew(new_size);
        }
        p
    }
}

#[global_allocator]
static ALLOCATOR: Counting = Counting;

/// The bytes on the heap now, and the most there have been since the last `reset_peak`.
pub fn heap() -> (usize, usize) {
    (LIVE.load(Ordering::Relaxed), PEAK.load(Ordering::Relaxed))
}

pub fn reset_peak() {
    PEAK.store(LIVE.load(Ordering::Relaxed), Ordering::Relaxed);
}

thread_local! {
    static RESERVED: Cell<Option<(*mut u8, usize)>> = const { Cell::new(None) };
}

/// The address of `length` bytes, aligned to 16, for a page to write a model file into before `take_reserved`.
pub fn reserve(length: usize) -> Result<usize, String> {
    let layout = Layout::from_size_align(length.max(1), 16).map_err(|e| e.to_string())?;
    let pointer = unsafe { alloc(layout) };
    if pointer.is_null() {
        return Err("out of memory".into());
    }
    RESERVED.with(|r| r.set(Some((pointer, length))));
    Ok(pointer as usize)
}

/// The bytes `reserve` handed out, once. They are never freed, since a model reads its weights from them for as long as it runs.
pub fn take_reserved() -> Option<&'static [u8]> {
    RESERVED.with(|r| r.take()).map(|(pointer, length)| unsafe { std::slice::from_raw_parts(pointer, length) })
}

/// A copy of `bytes` at an address aligned to 4, kept until the process ends.
pub fn leak_aligned(bytes: &[u8]) -> &'static [u8] {
    let mut words = vec![0u32; bytes.len().div_ceil(4)];
    let aligned: &'static mut [u8] = unsafe { std::slice::from_raw_parts_mut(words.as_mut_ptr().cast(), bytes.len()) };
    aligned.copy_from_slice(bytes);
    std::mem::forget(words);
    aligned
}
