//! The tensors and typed keys of a GGUF file, read in place. A runtime declares the keys and tensors of its layout and
//! `check`s them, and every typed getter refuses a missing or mistyped key.
use std::collections::{HashMap, HashSet};

use crate::weights::{BLOCK, F16, F32, Q4_1, Q8_0, Weights};

pub struct Tensor<'a> {
    /// In PyTorch's order; GGUF lists the innermost dimension first.
    pub shape: Vec<usize>,
    pub weights: Weights<'a>,
}

#[derive(Clone, Debug, PartialEq)]
pub enum Value {
    U8(u8),
    I8(i8),
    U16(u16),
    I16(i16),
    U32(u32),
    I32(i32),
    F32(f32),
    Bool(bool),
    Str(String),
    Array(Vec<Value>),
    U64(u64),
    I64(i64),
    F64(f64),
}

pub struct Gguf<'a> {
    pub keys: HashMap<String, Value>,
    pub tensors: HashMap<String, Tensor<'a>>,
}

impl Gguf<'_> {
    fn value(&self, key: &str) -> Result<&Value, String> {
        self.keys.get(key).ok_or_else(|| format!("the file has no key {key}"))
    }

    fn wrong(key: &str, want: &str) -> String {
        format!("key {key} is not {want}")
    }

    pub fn u32(&self, key: &str) -> Result<u32, String> {
        match self.value(key)? {
            Value::U32(v) => Ok(*v),
            _ => Err(Self::wrong(key, "a u32")),
        }
    }

    pub fn usize(&self, key: &str) -> Result<usize, String> {
        self.u32(key).map(|v| v as usize)
    }

    pub fn f32(&self, key: &str) -> Result<f32, String> {
        match self.value(key)? {
            Value::F32(v) => Ok(*v),
            _ => Err(Self::wrong(key, "an f32")),
        }
    }

    pub fn f64(&self, key: &str) -> Result<f64, String> {
        match self.value(key)? {
            Value::F64(v) => Ok(*v),
            _ => Err(Self::wrong(key, "an f64")),
        }
    }

    pub fn f64s(&self, key: &str) -> Result<Vec<f64>, String> {
        self.array(key, "an array of f64", |v| match v {
            Value::F64(x) => Some(*x),
            _ => None,
        })
    }

    pub fn bool(&self, key: &str) -> Result<bool, String> {
        match self.value(key)? {
            Value::Bool(v) => Ok(*v),
            _ => Err(Self::wrong(key, "a bool")),
        }
    }

    pub fn str(&self, key: &str) -> Result<&str, String> {
        match self.value(key)? {
            Value::Str(v) => Ok(v),
            _ => Err(Self::wrong(key, "a string")),
        }
    }

    fn array<T>(&self, key: &str, want: &str, each: impl Fn(&Value) -> Option<T>) -> Result<Vec<T>, String> {
        match self.value(key)? {
            Value::Array(items) => items.iter().map(|v| each(v).ok_or_else(|| Self::wrong(key, want))).collect(),
            _ => Err(Self::wrong(key, want)),
        }
    }

    pub fn strings(&self, key: &str) -> Result<Vec<String>, String> {
        self.array(key, "an array of strings", |v| match v {
            Value::Str(s) => Some(s.clone()),
            _ => None,
        })
    }

    pub fn f32s(&self, key: &str) -> Result<Vec<f32>, String> {
        self.array(key, "an array of f32", |v| match v {
            Value::F32(x) => Some(*x),
            _ => None,
        })
    }

    pub fn u32s(&self, key: &str) -> Result<Vec<u32>, String> {
        self.array(key, "an array of u32", |v| match v {
            Value::U32(x) => Some(*x),
            _ => None,
        })
    }

    pub fn i32s(&self, key: &str) -> Result<Vec<i32>, String> {
        self.array(key, "an array of i32", |v| match v {
            Value::I32(x) => Some(*x),
            _ => None,
        })
    }

    /// The file is `architecture` in `layout`. A runtime asks this before any other key, so that a file of another model
    /// or layout is refused for that reason and not for a key it lacks.
    pub fn require_layout(&self, architecture: &str, layout: u32) -> Result<(), String> {
        let found = self.str("general.architecture")?;
        if found != architecture {
            return Err(format!("the file is {found}, not {architecture}"));
        }
        let version = self.u32("chibi.layout").map_err(|_| format!("the file has no layout; this runtime reads layout {layout}"))?;
        if version != layout {
            return Err(format!("the file has layout {version}; this runtime reads layout {layout}"));
        }
        Ok(())
    }

    /// The file holds exactly the `tensors` a runtime declares.
    pub fn require_tensors(&self, tensors: &[String]) -> Result<(), String> {
        let want: HashSet<&str> = tensors.iter().map(String::as_str).collect();
        let missing: Vec<&str> = want.iter().copied().filter(|n| !self.tensors.contains_key(*n)).collect();
        let extra: Vec<&str> = self.tensors.keys().map(String::as_str).filter(|n| !want.contains(n)).collect();
        if let Some(name) = missing.first() {
            return Err(format!("the file has no tensor {name} ({} missing)", missing.len()));
        }
        if let Some(name) = extra.first() {
            return Err(format!("the file has a tensor {name} that the layout does not declare ({} such)", extra.len()));
        }
        Ok(())
    }

    pub fn tensor(&self, name: &str) -> Result<&Tensor<'_>, String> {
        self.tensors.get(name).ok_or_else(|| format!("the file has no tensor {name}"))
    }
}

struct Reader<'a> {
    bytes: &'a [u8],
    at: usize,
}

impl<'a> Reader<'a> {
    fn take(&mut self, count: usize) -> Result<&'a [u8], String> {
        let piece = self.bytes.get(self.at..self.at + count).ok_or("the GGUF file is cut short")?;
        self.at += count;
        Ok(piece)
    }

    fn u32(&mut self) -> Result<u32, String> {
        Ok(u32::from_le_bytes(self.take(4)?.try_into().unwrap()))
    }

    fn u64(&mut self) -> Result<u64, String> {
        Ok(u64::from_le_bytes(self.take(8)?.try_into().unwrap()))
    }

    fn string(&mut self) -> Result<String, String> {
        let length = self.u64()? as usize;
        String::from_utf8(self.take(length)?.to_vec()).map_err(|_| "a GGUF string is not UTF-8".to_owned())
    }

    fn value(&mut self, kind: u32) -> Result<Value, String> {
        let bytes = |r: &mut Self, n: usize| r.take(n);
        Ok(match kind {
            0 => Value::U8(bytes(self, 1)?[0]),
            1 => Value::I8(bytes(self, 1)?[0] as i8),
            2 => Value::U16(u16::from_le_bytes(bytes(self, 2)?.try_into().unwrap())),
            3 => Value::I16(i16::from_le_bytes(bytes(self, 2)?.try_into().unwrap())),
            4 => Value::U32(self.u32()?),
            5 => Value::I32(i32::from_le_bytes(bytes(self, 4)?.try_into().unwrap())),
            6 => Value::F32(f32::from_le_bytes(bytes(self, 4)?.try_into().unwrap())),
            7 => Value::Bool(bytes(self, 1)?[0] != 0),
            8 => Value::Str(self.string()?),
            9 => {
                let inner = self.u32()?;
                let count = self.u64()? as usize;
                Value::Array((0..count).map(|_| self.value(inner)).collect::<Result<_, _>>()?)
            }
            10 => Value::U64(self.u64()?),
            11 => Value::I64(i64::from_le_bytes(bytes(self, 8)?.try_into().unwrap())),
            12 => Value::F64(f64::from_le_bytes(bytes(self, 8)?.try_into().unwrap())),
            _ => return Err(format!("unknown GGUF value type {kind}")),
        })
    }
}

/// A tensor shape as text, such as "256 x 1024", for errors; Debug formatting would add its machinery to every module.
pub fn shape_text(shape: &[usize]) -> String {
    shape.iter().map(usize::to_string).collect::<Vec<_>>().join(" x ")
}

fn stored_size(name: &str, kind: u32, count: usize) -> Result<usize, String> {
    let blocks = || if count.is_multiple_of(BLOCK) { Ok(count / BLOCK) } else { Err(format!("{name} is not a whole number of blocks")) };
    match kind {
        F32 => Ok(4 * count),
        F16 => Ok(2 * count),
        Q8_0 => Ok(34 * blocks()?),
        Q4_1 => Ok(20 * blocks()?),
        _ => Err(format!("{name}: tensor type {kind} is not read (float32, float16, Q8_0 and Q4_1 are)")),
    }
}

/// `bytes` must start at an address aligned to 4: float32 tensors are read where they lie.
pub fn read(bytes: &[u8]) -> Result<Gguf<'_>, String> {
    let mut r = Reader { bytes, at: 0 };
    if r.u32()? != 0x4655_4747 {
        return Err("not a GGUF file".into());
    }
    r.u32()?;
    let count = r.u64()?;
    let keys = r.u64()?;
    let mut values = HashMap::new();
    for _ in 0..keys {
        let key = r.string()?;
        let kind = r.u32()?;
        values.insert(key, r.value(kind)?);
    }
    let alignment = match values.get("general.alignment") {
        Some(Value::U32(a)) => *a as usize,
        _ => 32,
    };
    let mut infos = Vec::new();
    for _ in 0..count {
        let name = r.string()?;
        let dims = r.u32()? as usize;
        let mut shape = (0..dims).map(|_| r.u64().map(|d| d as usize)).collect::<Result<Vec<_>, _>>()?;
        shape.reverse();
        let kind = r.u32()?;
        infos.push((name, shape, kind, r.u64()? as usize));
    }
    let start = r.at.next_multiple_of(alignment);
    let mut tensors = HashMap::new();
    for (name, shape, kind, offset) in infos {
        let count: usize = shape.iter().product();
        let size = stored_size(&name, kind, count)?;
        let raw = bytes.get(start + offset..start + offset + size).ok_or_else(|| format!("{name} lies past the end"))?;
        let weights = match kind {
            F32 => {
                if !(raw.as_ptr() as usize).is_multiple_of(4) {
                    return Err(format!("{name} is not aligned to 4 bytes"));
                }
                Weights::F32(unsafe { std::slice::from_raw_parts(raw.as_ptr().cast::<f32>(), count) })
            }
            F16 => Weights::F16(raw),
            Q8_0 => Weights::Q8(raw),
            _ => Weights::Q4(raw),
        };
        tensors.insert(name, Tensor { shape, weights });
    }
    Ok(Gguf { keys: values, tensors })
}
