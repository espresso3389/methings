//! Reading the NumPy .npy files that `reference/<model>/dump.py` writes, for the checks. Only C-order arrays of
//! little-endian floats, signed integers and booleans are read; their values come back as f64, which holds every f32
//! and every integer a dump holds exactly.
use std::path::Path;

pub struct Array {
    pub shape: Vec<usize>,
    pub values: Vec<f64>,
}

impl Array {
    pub fn f32s(&self) -> Vec<f32> {
        self.values.iter().map(|&v| v as f32).collect()
    }

    pub fn usizes(&self) -> Vec<usize> {
        self.values.iter().map(|&v| v as usize).collect()
    }

    pub fn u32s(&self) -> Vec<u32> {
        self.values.iter().map(|&v| v as u32).collect()
    }
}

/// The value of `key` in a .npy header: a tuple up to its `)`, anything else up to the next `,` or `}`.
fn field<'h>(header: &'h str, key: &str) -> Result<&'h str, String> {
    let start = header.find(&format!("'{key}':")).ok_or_else(|| format!("the header has no {key}"))? + key.len() + 3;
    let rest = header[start..].trim_start();
    let end = if rest.starts_with('(') { rest.find(')').map(|i| i + 1) } else { rest.find([',', '}']) };
    Ok(rest[..end.unwrap_or(rest.len())].trim())
}

pub fn parse(bytes: &[u8]) -> Result<Array, String> {
    if bytes.len() < 10 || &bytes[..6] != b"\x93NUMPY" {
        return Err("not a .npy file".into());
    }
    let (length, at) = match bytes[6] {
        1 => (u16::from_le_bytes([bytes[8], bytes[9]]) as usize, 10),
        2 | 3 => (u32::from_le_bytes(bytes[8..12].try_into().unwrap()) as usize, 12),
        v => return Err(format!(".npy version {v}")),
    };
    let header = std::str::from_utf8(bytes.get(at..at + length).ok_or("the header is cut short")?)
        .map_err(|e| e.to_string())?;
    if field(header, "fortran_order")? != "False" {
        return Err("a Fortran-order array".into());
    }
    let descr = field(header, "descr")?.trim_matches('\'');
    let shape: Vec<usize> = field(header, "shape")?
        .trim_matches(|c| c == '(' || c == ')')
        .split(',')
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(|s| s.parse().map_err(|_| format!("the shape has {s}")))
        .collect::<Result<_, _>>()?;
    let count: usize = shape.iter().product();
    let data = &bytes[at + length..];
    let size = match descr {
        "|b1" | "|i1" | "|u1" => 1,
        "<i2" | "<f2" => 2,
        "<f4" | "<i4" => 4,
        "<f8" | "<i8" => 8,
        _ => return Err(format!("the type {descr}")),
    };
    if data.len() != count * size {
        return Err(format!("{} bytes of data for {count} values of {descr}", data.len()));
    }
    let values = data
        .chunks_exact(size)
        .map(|b| match descr {
            "|b1" | "|u1" => b[0] as f64,
            "|i1" => b[0] as i8 as f64,
            "<i2" => i16::from_le_bytes([b[0], b[1]]) as f64,
            "<f2" => crate::weights::half(u16::from_le_bytes([b[0], b[1]])) as f64,
            "<f4" => f32::from_le_bytes(b.try_into().unwrap()) as f64,
            "<i4" => i32::from_le_bytes(b.try_into().unwrap()) as f64,
            "<f8" => f64::from_le_bytes(b.try_into().unwrap()),
            _ => i64::from_le_bytes(b.try_into().unwrap()) as f64,
        })
        .collect();
    Ok(Array { shape, values })
}

pub fn read(path: &Path) -> Result<Array, String> {
    let bytes = std::fs::read(path).map_err(|e| format!("{}: {e}", path.display()))?;
    parse(&bytes).map_err(|e| format!("{}: {e}", path.display()))
}

#[cfg(test)]
mod tests {
    use super::*;

    fn npy(descr: &str, shape: &str, data: &[u8]) -> Vec<u8> {
        let mut header = format!("{{'descr': '{descr}', 'fortran_order': False, 'shape': {shape}, }}");
        while (10 + header.len() + 1) % 64 != 0 {
            header.push(' ');
        }
        header.push('\n');
        let mut out = b"\x93NUMPY\x01\x00".to_vec();
        out.extend((header.len() as u16).to_le_bytes());
        out.extend(header.as_bytes());
        out.extend(data);
        out
    }

    #[test]
    fn reads_the_shapes_and_values_numpy_writes() {
        let floats: Vec<u8> = [1.5f32, -2.0, 0.25, 8.0, 3.0, -1.0].iter().flat_map(|v| v.to_le_bytes()).collect();
        let a = parse(&npy("<f4", "(2, 3)", &floats)).unwrap();
        assert_eq!((a.f32s(), a.shape), (vec![1.5, -2.0, 0.25, 8.0, 3.0, -1.0], vec![2, 3]));
        let ints: Vec<u8> = [7i64, -3].iter().flat_map(|v| v.to_le_bytes()).collect();
        let b = parse(&npy("<i8", "(2,)", &ints)).unwrap();
        assert_eq!((b.shape, b.values), (vec![2], vec![7.0, -3.0]));
        let c = parse(&npy("<f8", "()", &0.1f64.to_le_bytes())).unwrap();
        assert_eq!((c.shape, c.values), (vec![], vec![0.1]));
    }
}
