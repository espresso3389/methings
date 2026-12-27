//! chibi-yomi's readings and long morae as layer 1 of chibi-tts's layout ja-l1-1, the conversion of listen/to_layer1.py's
//! layer1(text, tokens, odaka=True, longs=...), without Haqumei:
//!
//! - Kana become phones by the ONE and TWO tables of check.py. ー repeats the vowel before it; ンー repeats ン.
//! - ウ after an o-row mora and イ after an e-row mora become the vowel before them where the model says the mora is long.
//! - Pitch follows the Tokyo pattern in each phrase: the first mora low and the rest high, or only the first high when the
//!   nucleus is the first mora. The nucleus is 3 and the morae after it 1. A final ' makes the phrase's last mora 3. A
//!   phrase without a nucleus stays 2 to its end.
//! - / becomes <sp> and _ stays _. The sentence ends with the mark after the text's last word: ? for ？, ! for ！, _ for
//!   any other mark.
//! - A sentence starts with <bos> and ends with <eos>. Symbols that are not phones have pitch 0.

const SMALL: &str = "ァィゥェォャュョヮ";

fn one(c: char) -> Option<&'static str> {
    Some(match c {
        'ア' => "a", 'イ' => "i", 'ウ' => "u", 'エ' => "e", 'オ' => "o",
        'カ' => "k a", 'キ' => "k i", 'ク' => "k u", 'ケ' => "k e", 'コ' => "k o",
        'ガ' => "g a", 'ギ' => "g i", 'グ' => "g u", 'ゲ' => "g e", 'ゴ' => "g o",
        'サ' => "s a", 'シ' => "sh i", 'ス' => "s u", 'セ' => "s e", 'ソ' => "s o",
        'ザ' => "z a", 'ジ' => "j i", 'ズ' => "z u", 'ゼ' => "z e", 'ゾ' => "z o",
        'タ' => "t a", 'チ' => "ch i", 'ツ' => "ts u", 'テ' => "t e", 'ト' => "t o",
        'ダ' => "d a", 'ヂ' => "j i", 'ヅ' => "z u", 'デ' => "d e", 'ド' => "d o",
        'ナ' => "n a", 'ニ' => "n i", 'ヌ' => "n u", 'ネ' => "n e", 'ノ' => "n o",
        'ハ' => "h a", 'ヒ' => "h i", 'フ' => "f u", 'ヘ' => "h e", 'ホ' => "h o",
        'バ' => "b a", 'ビ' => "b i", 'ブ' => "b u", 'ベ' => "b e", 'ボ' => "b o",
        'パ' => "p a", 'ピ' => "p i", 'プ' => "p u", 'ペ' => "p e", 'ポ' => "p o",
        'マ' => "m a", 'ミ' => "m i", 'ム' => "m u", 'メ' => "m e", 'モ' => "m o",
        'ヤ' => "y a", 'ユ' => "y u", 'ヨ' => "y o",
        'ラ' => "r a", 'リ' => "r i", 'ル' => "r u", 'レ' => "r e", 'ロ' => "r o",
        'ワ' => "w a", 'ヰ' => "i", 'ヱ' => "e", 'ヲ' => "o", 'ン' => "N", 'ッ' => "cl", 'ヴ' => "v u",
        'ヷ' => "v a", 'ヸ' => "v i", 'ヹ' => "v e", 'ヺ' => "v o",
        'ァ' => "a", 'ィ' => "i", 'ゥ' => "u", 'ェ' => "e", 'ォ' => "o", 'ャ' => "y a", 'ュ' => "y u", 'ョ' => "y o", 'ヮ' => "w a",
        _ => return None,
    })
}

pub(crate) fn two(pair: &str) -> Option<String> {
    let mut it = pair.chars();
    let (head, small) = (it.next()?, it.next()?);
    let consonant = match head {
        'キ' => Some("ky"), 'ギ' => Some("gy"), 'シ' => Some("sh"), 'ジ' => Some("j"), 'チ' => Some("ch"), 'ニ' => Some("ny"),
        'ヒ' => Some("hy"), 'ビ' => Some("by"), 'ピ' => Some("py"), 'ミ' => Some("my"), 'リ' => Some("ry"), 'ヂ' => Some("j"),
        _ => None,
    };
    if let Some(c) = consonant {
        let vowel = match small { 'ャ' => "a", 'ュ' => "u", 'ョ' => "o", 'ェ' => "e", _ => return None };
        return Some(format!("{c} {vowel}"));
    }
    Some(match pair {
        "ファ" => "f a", "フィ" => "f i", "フェ" => "f e", "フォ" => "f o", "フュ" => "fy u", "フャ" => "fy a", "フョ" => "fy o",
        "ティ" => "t i", "ディ" => "d i", "トゥ" => "t u", "ドゥ" => "d u", "テュ" => "ty u", "デュ" => "dy u",
        "テャ" => "ty a", "テョ" => "ty o", "デャ" => "dy a", "デョ" => "dy o",
        "ウィ" => "w i", "ウェ" => "w e", "ウォ" => "w o",
        "ヴァ" => "v a", "ヴィ" => "v i", "ヴェ" => "v e", "ヴォ" => "v o",
        "ツァ" => "ts a", "ツィ" => "ts i", "ツェ" => "ts e", "ツォ" => "ts o",
        "スィ" => "s i", "ズィ" => "z i", "イェ" => "y e",
        "クァ" => "kw a", "クィ" => "kw i", "クェ" => "kw e", "クォ" => "kw o", "クヮ" => "kw a",
        "グァ" => "gw a", "グィ" => "gw i", "グェ" => "gw e", "グォ" => "gw o", "グヮ" => "gw a",
        _ => return None,
    }.to_string())
}

fn is_vowel(p: &str) -> bool {
    matches!(p, "a" | "i" | "u" | "e" | "o")
}

fn vowel(mora: &[String]) -> Option<String> {
    mora.iter().rev().find(|p| is_vowel(p)).cloned()
}

/// The phones of each mora of `kana`, as check.py's moras_of; an error for a character that is not kana.
pub fn moras_of(kana: &str) -> Result<Vec<Vec<String>>, String> {
    let chars: Vec<char> = kana.chars().collect();
    let mut out: Vec<Vec<String>> = Vec::new();
    let mut i = 0;
    while i < chars.len() {
        if i + 1 < chars.len() && SMALL.contains(chars[i + 1]) {
            let pair: String = chars[i..i + 2].iter().collect();
            if let Some(phones) = two(&pair) {
                out.push(phones.split(' ').map(str::to_owned).collect());
                i += 2;
                continue;
            }
        }
        let c = chars[i];
        if c == 'ー' {
            if out.last().is_some_and(|m| m.len() == 1 && m[0] == "N") {
                out.push(vec!["N".into()]);
            } else {
                let last = out.iter().rev().flat_map(|m| m.iter().rev()).find(|p| is_vowel(p)).cloned()
                    .ok_or("ー with no vowel before it")?;
                out.push(vec![last]);
            }
        } else if let Some(phones) = one(c) {
            out.push(phones.split(' ').map(str::to_owned).collect());
        } else {
            return Err(format!("not a kana: {c}"));
        }
        i += 1;
    }
    Ok(out)
}

pub struct Layer1 {
    pub symbols: Vec<String>,
    pub pitch: Vec<u8>,
}

/// Layer 1 of a sentence in NFKC, from its readings (as Model::read writes them) and whether each mora is long.
pub fn layer1(text: &str, tokens: &str, longs: &[bool]) -> Result<Layer1, String> {
    // Phrases as labels.analysis_of and to_layer1.odaka_ends split them.
    let mut phrases: Vec<(String, char)> = Vec::new();
    let mut current = String::new();
    for c in tokens.chars() {
        match c {
            '/' | '_' => {
                phrases.push((std::mem::take(&mut current), c));
            }
            '？' => {}
            _ => current.push(c),
        }
    }
    phrases.push((current, ' '));
    let mut moras: Vec<Vec<String>> = Vec::new();
    let mut high: Vec<bool> = Vec::new();
    let mut breaks: Vec<Option<char>> = Vec::new();
    let mut falls_at_end: Vec<bool> = Vec::new();
    for (reading, separator) in &phrases {
        let plain: String = reading.chars().filter(|&c| c != '\'').collect();
        if plain.is_empty() {
            continue;
        }
        let phrase = moras_of(&plain)?;
        let n = phrase.len();
        let mut nucleus = match reading.find('\'') {
            Some(at) if at > 0 => moras_of(&reading[..at])?.len(),
            _ => n,
        };
        if nucleus >= n {
            nucleus = 0;
        }
        for j in 0..n {
            let h = if nucleus == 1 { j == 0 } else { j > 0 && (nucleus == 0 || j < nucleus) };
            high.push(h);
            breaks.push(None);
            falls_at_end.push(false);
        }
        moras.extend(phrase);
        if reading.ends_with('\'') {
            *falls_at_end.last_mut().unwrap() = true;
        }
        if *separator != ' ' {
            *breaks.last_mut().unwrap() = Some(*separator);
        }
    }
    if moras.is_empty() {
        return Err("nothing to read".into());
    }
    *breaks.last_mut().unwrap() = None;
    let mut spoken: Vec<Vec<String>> = Vec::new();
    for (j, mora) in moras.iter().enumerate() {
        let mut mora = mora.clone();
        if let Some(previous) = spoken.last() {
            let before = vowel(previous);
            let candidate = mora.len() == 1 && matches!((before.as_deref(), mora[0].as_str()), (Some("o"), "u") | (Some("e"), "i"));
            if candidate && longs.len() == moras.len() && longs[j] {
                mora = vec![before.unwrap()];
            }
        }
        spoken.push(mora);
    }
    let mut symbols = vec!["<bos>".to_string()];
    let mut pitch = vec![0u8];
    let count = spoken.len();
    for (j, mora) in spoken.iter().enumerate() {
        let last_of_phrase = breaks[j].is_some() || j + 1 == count;
        let mut value = if !high[j] { 1 } else if !last_of_phrase && !high[j + 1] { 3 } else { 2 };
        if falls_at_end[j] {
            value = 3;
        }
        for p in mora {
            symbols.push(p.clone());
            pitch.push(value);
        }
        if let Some(b) = breaks[j] {
            symbols.push(if b == '/' { "<sp>".into() } else { "_".into() });
            pitch.push(0);
        }
    }
    let trimmed = text.trim();
    let trailing: String = trimmed.chars().rev().take_while(|&c| !(c.is_alphanumeric() || c == '_')).collect();
    let fin = if trailing.contains('?') { "?" } else if trailing.contains('!') { "!" } else if !trailing.trim().is_empty() { "_" } else { "" };
    if !fin.is_empty() {
        symbols.push(fin.into());
        pitch.push(0);
    }
    symbols.push("<eos>".into());
    pitch.push(0);
    Ok(Layer1 { symbols, pitch })
}
