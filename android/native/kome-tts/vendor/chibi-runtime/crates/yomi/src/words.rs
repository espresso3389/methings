//! Words whose readings are given, as chibi-yomi's words.py reads them: units, a dictionary's words, and where a sentence
//! has them. An English word is replaced by its kana before the model reads the sentence. Any other word stays as written,
//! and its kana take the place of those the reading head gives for its characters, before the accent head.
use std::collections::HashMap;

use crate::layer1::{moras_of, two};

/// The first line of a dictionary of English words without accents, and of one of any words.
const ENGLISH: &str = "chibi-yomi-words 2";
const DICTIONARY: &str = "chibi-yomi-words 3";
const SMALL: &str = "ァィゥェォャュョヮ";

/// Units written in letters, read in place of the letters right after a number (a space between them is dropped):
/// chibi-yomi's text.UNITS, the units of two or more letters that mean nothing else there and that the model misreads.
const UNITS: &[(&str, &str)] = &[
    ("ft", "フィート"), ("yd", "ヤード"), ("oz", "オンス"), ("lb", "ポンド"), ("lbs", "ポンド"), ("kL", "キロリットル"),
    ("ms", "ミリ秒"), ("sec", "秒"), ("min", "分"), ("mph", "マイル毎時"),
    ("kV", "キロボルト"), ("mA", "ミリアンペア"), ("Wh", "ワットアワー"), ("mAh", "ミリアンペアアワー"),
    ("mH", "ミリヘンリー"),
    ("kPa", "キロパスカル"), ("MPa", "メガパスカル"), ("GPa", "ギガパスカル"), ("atm", "気圧"), ("bar", "バール"),
    ("kB", "キロバイト"), ("bps", "ビーピーエス"), ("kbps", "キロビーピーエス"), ("Mbps", "メガビーピーエス"),
    ("Gbps", "ギガビーピーエス"),
    ("kJ", "キロジュール"), ("MJ", "メガジュール"), ("cal", "カロリー"),
    ("eV", "エレクトロンボルト"), ("keV", "キロエレクトロンボルト"), ("MeV", "メガエレクトロンボルト"),
    ("GeV", "ギガエレクトロンボルト"), ("TeV", "テラエレクトロンボルト"),
    ("Da", "ダルトン"), ("kDa", "キロダルトン"), ("lx", "ルクス"), ("lm", "ルーメン"), ("px", "ピクセル"),
    ("pt", "ポイント"),
    ("Gy", "グレイ"), ("mGy", "ミリグレイ"), ("Sv", "シーベルト"), ("mSv", "ミリシーベルト"), ("Bq", "ベクレル"),
    ("kBq", "キロベクレル"), ("kN", "キロニュートン"),
];

/// A word whose reading is given: the characters start..end of the text the model reads, its kana, and its accent (the
/// number of morae before the pitch falls, 0 where it does not, None where the accent head decides).
#[derive(Clone, Debug, PartialEq)]
pub struct Span {
    pub start: usize,
    pub end: usize,
    pub kana: String,
    pub accent: Option<usize>,
}

/// Whether `c` is a Latin letter other than an ASCII one (chibi-yomi's text.OTHER_LATIN) or a combining mark.
fn is_other_latin(c: char) -> bool {
    matches!(c, 'À'..='Ö' | 'Ø'..='ö' | 'ø'..='ɏ' | 'Ḁ'..='ỿ' | '\u{300}'..='\u{36f}')
}

fn is_latin_or_digit(c: char) -> bool {
    c.is_ascii_alphanumeric() || is_other_latin(c)
}

/// Whether byte `at` of `text` is between two Latin letters or digits.
fn inside_run(text: &str, at: usize) -> bool {
    text[..at].chars().next_back().is_some_and(is_latin_or_digit) && text[at..].chars().next().is_some_and(is_latin_or_digit)
}

/// Whether `word` is replaced by its kana before the model reads the sentence, in any case: four or more ASCII letters,
/// since shorter ones can change their reading with their case (IT and it), or a phrase of two or more words of any length
/// joined by single spaces, read as a whole.
fn is_english(word: &str) -> bool {
    let letters = |w: &str| !w.is_empty() && w.bytes().all(|b| b.is_ascii_alphabetic());
    if word.contains(' ') { word.split(' ').all(letters) } else { word.len() >= 4 && letters(word) }
}

/// Kana -> the kana of each mora (ー, ッ and ン are morae of their own).
pub fn split_moras(kana: &str) -> Vec<String> {
    let mut out: Vec<String> = Vec::new();
    let mut chars = kana.chars().peekable();
    while let Some(c) = chars.next() {
        let mut mora = String::from(c);
        if let Some(&small) = chars.peek().filter(|&&s| SMALL.contains(s)) {
            mora.push(small);
            if two(&mora).is_some() {
                chars.next();
            } else {
                mora.pop();
            }
        }
        out.push(mora);
    }
    out
}

/// A reading, katakana with at most one ' after the mora the pitch falls after -> its kana and accent: フカ'ツ 2, サクラ' 3
/// (it falls after the word), 'サクラ 0 (it does not fall), サクラ None (left to the accent head).
fn kana_and_accent(reading: &str) -> Result<(String, Option<usize>), String> {
    let (before, after) = reading.split_once('\'').unwrap_or((reading, ""));
    let kana = format!("{before}{after}");
    if kana.is_empty() || !kana.chars().all(|c| matches!(c, 'ァ'..='ヺ' | 'ー')) {
        return Err(format!("not katakana with at most one ': {reading}"));
    }
    moras_of(&kana).map_err(|e| format!("{e}: {reading}"))?;
    if !reading.contains('\'') {
        return Ok((kana, None));
    }
    let accent = split_moras(before).len();
    if accent + split_moras(after).len() != split_moras(&kana).len() {
        return Err(format!("' inside a mora: {reading}"));
    }
    Ok((kana, Some(accent)))
}

/// Why a word and its reading, both in NFKC, cannot be in a dictionary.
pub fn check(word: &str, reading: &str) -> Result<(), String> {
    if word.is_empty() || word != word.trim() || word.contains(['\t', '\r', '\n']) {
        return Err(format!("not a word: {word:?}"));
    }
    let (kana, _) = kana_and_accent(reading).map_err(|e| format!("the reading of {word} is {e}"))?;
    // It would join the last mora before the word.
    if kana.starts_with(|c| SMALL.contains(c)) {
        return Err(format!("the reading of {word} starts with a small kana: {reading}"));
    }
    Ok(())
}

/// The run of letters text[start..end] read as a unit -> (where its replacement starts, the reading), or None if it is
/// not one of UNITS right after a digit (or a digit and a space) and before anything but a digit.
fn unit_at(text: &str, start: usize, end: usize) -> Option<(usize, &'static str)> {
    let reading = UNITS.iter().find(|(unit, _)| *unit == &text[start..end])?.1;
    let bytes = text.as_bytes();
    if bytes.get(end).is_some_and(u8::is_ascii_digit) {
        return None;
    }
    if start >= 1 && bytes[start - 1].is_ascii_digit() {
        return Some((start, reading));
    }
    if start >= 2 && bytes[start - 1] == b' ' && bytes[start - 2].is_ascii_digit() {
        return Some((start - 1, reading));
    }
    None
}

/// The words of a dictionary with their readings, and where a sentence has them.
#[derive(Clone, Default)]
pub struct Words {
    /// Keyed by the word or phrase in lower case.
    english: HashMap<String, String>,
    /// Keyed by the word as written.
    others: HashMap<String, String>,
    /// The most words an English key has, and the most characters another has.
    longest_phrase: usize,
    longest: usize,
}

impl Words {
    fn insert(&mut self, word: &str, reading: &str) {
        if is_english(word) {
            self.longest_phrase = self.longest_phrase.max(word.split(' ').count());
            self.english.insert(word.to_ascii_lowercase(), reading.to_owned());
        } else {
            self.longest = self.longest.max(word.chars().count());
            self.others.insert(word.to_owned(), reading.to_owned());
        }
    }

    pub fn len(&self) -> usize {
        self.english.len() + self.others.len()
    }

    pub fn is_empty(&self) -> bool {
        self.len() == 0
    }

    /// The words of a dictionary file: its first line, then a word, a tab and its reading a line. After
    /// chibi-yomi-words 2 the words are English and have no accents.
    pub fn parse(tsv: &str) -> Result<Words, String> {
        let mut lines = tsv.lines();
        let first = lines.next().unwrap_or_default();
        if first != ENGLISH && first != DICTIONARY {
            return Err(format!("the dictionary does not start with the line {ENGLISH} or {DICTIONARY}"));
        }
        let mut words = Words::default();
        for (number, line) in (2..).zip(lines) {
            let (word, reading) = line
                .split_once('\t')
                .filter(|(_, reading)| !reading.contains('\t'))
                .ok_or_else(|| format!("line {number} of the dictionary is not a word, a tab and its reading"))?;
            if first == ENGLISH && (!is_english(word) || reading.contains('\'')) {
                return Err(format!("line {number} of the dictionary is not an English word of four or more letters or a \
                                    phrase, and its kana, which {ENGLISH} has: {line:?}"));
            }
            check(word, reading).map_err(|e| format!("line {number} of the dictionary: {e}"))?;
            words.insert(word, reading);
        }
        Ok(words)
    }

    /// Adds a word, or replaces its reading.
    pub fn add(&mut self, word: &str, reading: &str) -> Result<(), String> {
        check(word, reading)?;
        self.insert(word, reading);
        Ok(())
    }

    /// Adds the words of `other`, whose readings replace those of the same words here.
    pub fn extend(&mut self, other: Words) {
        self.longest_phrase = self.longest_phrase.max(other.longest_phrase);
        self.longest = self.longest.max(other.longest);
        self.english.extend(other.english);
        self.others.extend(other.others);
    }

    /// `text`, a sentence in NFKC, as the model reads it, and the spans of its words, those of `given` before these. From
    /// left to right, the longest word at each place is taken. Units and English words are replaced by their kana here, and
    /// have a span only for an accent; other words stay as they are written and have a span for their kana. Only whole
    /// runs of ASCII letters are English words, and a run with a Latin letter that is not ASCII (Zürich) is left to the
    /// model.
    pub fn find(&self, text: &str, given: &Words) -> (String, Vec<Span>) {
        let runs = ascii_runs(text);
        let layers = [given, self];
        let longest = given.longest.max(self.longest);
        let (mut out, mut spans) = (String::with_capacity(text.len()), Vec::new());
        // How much of the text is in `out`, how many characters that has, and the first run that has not begun yet.
        let (mut done, mut count, mut run) = (0, 0, 0);
        for (at, _) in text.char_indices() {
            if at < done {
                continue;
            }
            while run < runs.len() && runs[run].0 < at {
                run += 1;
            }
            let here = runs.get(run).filter(|r| r.0 == at);
            let unit = here.and_then(|&(start, end)| unit_at(text, start, end).map(|(from, reading)| (from, end, reading)));
            let english = if here.is_some() && unit.is_none() { english_at(&layers, text, &runs[run..]) } else { None };
            let replaced = unit.map(|u| u.1).or(english.map(|e| e.0));
            let other = other_at(&layers, longest, text, at).filter(|&(end, _)| replaced.is_none_or(|r| end >= r));
            let (start, end, kana, accent, stays) = match (other, unit, english) {
                (Some((end, reading)), _, _) => {
                    let (kana, accent) = kana_and_accent(reading).expect("a checked reading");
                    (at, end, kana, accent, true)
                }
                (None, Some((from, end, reading)), _) => (from, end, reading.to_owned(), None, false),
                (None, None, Some((end, reading))) => {
                    let (kana, accent) = kana_and_accent(reading).expect("a checked reading");
                    (at, end, kana, accent, false)
                }
                (None, None, None) => continue,
            };
            out.push_str(&text[done..start]);
            count += text[done..start].chars().count();
            let written = if stays { &text[start..end] } else { &kana };
            let next = count + written.chars().count();
            out.push_str(written);
            if stays || accent.is_some() {
                spans.push(Span { start: count, end: next, kana, accent });
            }
            (done, count) = (end, next);
        }
        out.push_str(&text[done..]);
        (out, spans)
    }
}

/// The runs of Latin letters whose letters are all ASCII.
fn ascii_runs(text: &str) -> Vec<(usize, usize)> {
    let mut runs = Vec::new();
    // Where the current run of Latin letters began, and whether its letters are all ASCII.
    let mut run: Option<(usize, bool)> = None;
    for (at, c) in text.char_indices().chain([(text.len(), ' ')]) {
        if c.is_ascii_alphabetic() || is_other_latin(c) {
            let (start, ascii) = run.unwrap_or((at, true));
            run = Some((start, ascii && c.is_ascii()));
        } else if let Some((start, ascii)) = run.take() {
            if ascii {
                runs.push((start, at));
            }
        }
    }
    runs
}

/// The longest English phrase or word that starts at runs[0] -> its end and its reading, from the first of `layers` that
/// has it. The runs of a phrase must be joined by spaces alone.
fn english_at<'a>(layers: &[&'a Words], text: &str, runs: &[(usize, usize)]) -> Option<(usize, &'a str)> {
    let longest = layers.iter().map(|w| w.longest_phrase).max().unwrap_or(0);
    for n in (1..=longest.min(runs.len())).rev() {
        if runs[..n].windows(2).any(|w| !text[w[0].1..w[1].0].bytes().all(|b| b == b' ')) {
            continue;
        }
        let key = runs[..n].iter().map(|&(s, e)| text[s..e].to_ascii_lowercase()).collect::<Vec<_>>().join(" ");
        if let Some(reading) = layers.iter().find_map(|w| w.english.get(&key)) {
            return Some((runs[n - 1].1, reading));
        }
    }
    None
}

/// The longest word that is not English and is written at text[start..], of at most `longest` characters -> its end and its
/// reading. A word that starts or ends with a Latin letter or a digit is not found beside another (the GPT of GPTs, the 3月
/// of 13月).
fn other_at<'a>(layers: &[&'a Words], longest: usize, text: &str, start: usize) -> Option<(usize, &'a str)> {
    if longest == 0 || inside_run(text, start) {
        return None;
    }
    let ends: Vec<usize> = text[start..].char_indices().take(longest).map(|(i, c)| start + i + c.len_utf8()).collect();
    ends.into_iter().rev().find_map(|end| {
        let reading = layers.iter().find_map(|w| w.others.get(&text[start..end]))?;
        (!inside_run(text, end)).then_some((end, reading.as_str()))
    })
}

/// The kana the reading head gave, each with the index of its character, with those of each span's characters replaced by
/// the span's -> the kana, and the bytes of it that each span's are.
pub fn take_kana(kana: &[(&str, usize)], spans: &[Span]) -> (String, Vec<(usize, usize)>) {
    let (mut out, mut places) = (String::new(), Vec::new());
    let mut rest = kana.iter().peekable();
    for span in spans {
        while let Some((k, _)) = rest.next_if(|k| k.1 < span.start) {
            out.push_str(k);
        }
        while rest.next_if(|k| k.1 < span.end).is_some() {}
        places.push((out.len(), out.len() + span.kana.len()));
        out.push_str(&span.kana);
    }
    out.extend(rest.map(|k| k.0));
    (out, places)
}

/// The accent head's answers for each mora: whether the pitch falls after it, the boundary after it as an index of the
/// model's boundaries, and whether it is long.
pub struct Answers {
    pub falls: Vec<bool>,
    pub bounds: Vec<usize>,
    pub long: Vec<bool>,
}

impl Answers {
    /// Changes the answers so that words are said as given: for each, the bytes `places` of the kana of `moras` that are its
    /// own and its accent. A reading writes its long vowels with ー, so none of its morae is made long. A word with an
    /// accent starts a phrase, with the boundary `phrase` where the accent head put none, has no boundary inside, and is the
    /// only one in its phrase to set where the pitch falls, particles after it included.
    pub fn take_accents(&mut self, moras: &[String], places: &[(usize, usize)], accents: &[Option<usize>], phrase: usize) {
        let ends: Vec<usize> = moras.iter().scan(0, |end, m| { *end += m.len(); Some(*end) }).collect();
        // The first and the last mora of each word.
        let words: Vec<(usize, usize)> = places.iter()
            .map(|&(start, end)| (ends.partition_point(|&e| e <= start), ends.partition_point(|&e| e < end))).collect();
        for (&(first, last), accent) in words.iter().zip(accents) {
            self.long[first..=last].fill(false);
            if accent.is_some() {
                self.bounds[first..last].fill(0);
                if first > 0 && self.bounds[first - 1] == 0 {
                    self.bounds[first - 1] = phrase;
                }
            }
        }
        for (&(first, last), accent) in words.iter().zip(accents) {
            let Some(accent) = accent else { continue };
            let end = (last..moras.len()).find(|&j| self.bounds[j] > 0).unwrap_or(moras.len() - 1);
            for j in first..=end {
                self.falls[j] = j + 1 - first == *accent;
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn words(pairs: &[(&str, &str)]) -> Words {
        let mut words = Words::default();
        for (word, reading) in pairs {
            words.add(word, reading).unwrap();
        }
        words
    }

    /// The text the model reads.
    fn replaced(words: &Words, text: &str) -> String {
        words.find(text, &Words::default()).0
    }

    /// What is written at each word found in `text`, with its kana and accent.
    fn found(pairs: &[(&str, &str)], text: &str) -> Vec<(String, String, Option<usize>)> {
        let (out, spans) = words(pairs).find(text, &Words::default());
        spans.into_iter().map(|s| (out.chars().skip(s.start).take(s.end - s.start).collect(), s.kana, s.accent)).collect()
    }

    fn span(start: usize, end: usize, kana: &str, accent: Option<usize>) -> Span {
        Span { start, end, kana: kana.into(), accent }
    }

    #[test]
    fn a_file_that_is_not_a_dictionary_is_refused() {
        for bad in ["word\tワード\n", "chibi-yomi-words 1\nword\tワード\n", "chibi-yomi-words 2\nwork\n",
                    "chibi-yomi-words 2\nwork\tワーク\tx\n", "chibi-yomi-words 2\nwork\tわーく\n",
                    "chibi-yomi-words 2\nIT\tアイティー\n", "chibi-yomi-words 2\nmail\tーメール\n",
                    "chibi-yomi-words 2\nthank  you\tサンキュー\n", "chibi-yomi-words 2\n深津\tフカツ\n",
                    "chibi-yomi-words 2\nmail\tメ'ール\n", "chibi-yomi-words 3\n 深津\tフカツ\n",
                    "chibi-yomi-words 3\n深津\t\n", "chibi-yomi-words 3\n深津\t'\n",
                    "chibi-yomi-words 3\n深津\tフ'カ'ツ\n", "chibi-yomi-words 3\n深津\tフカ/ツ\n",
                    "chibi-yomi-words 3\n今日\tキ'ョウ\n", "chibi-yomi-words 3\n今日\tョウ\n"] {
            assert!(Words::parse(bad).is_err(), "{bad:?}");
        }
    }

    #[test]
    fn english_words_are_replaced_in_any_case_and_only_as_whole_runs() {
        let words = Words::parse("chibi-yomi-words 2\nword\tワード\nrich\tリッチ\npush\tプッシュ\n").unwrap();
        assert_eq!(replaced(&words, "Wordとkeyword、word2、WORD"), "ワードとkeyword、ワード2、ワード");
        assert_eq!(replaced(&words, "Zürichのrich"), "Zürichのリッチ");
        assert_eq!(replaced(&words, "pushé push\u{301} push"), "pushé push\u{301} プッシュ");
    }

    #[test]
    fn a_phrase_is_read_as_a_whole_before_its_words() {
        let words = words(&[("thank", "サンク"), ("thank you", "サンキュー"), ("thank you for coming", "サンキューフォーカミング")]);
        assert_eq!(replaced(&words, "Thank youと言った"), "サンキューと言った");
        assert_eq!(replaced(&words, "THANK  YOU FOR COMING!"), "サンキューフォーカミング!");
        assert_eq!(replaced(&words, "Thank you forと書いた"), "サンキュー forと書いた");
        assert_eq!(replaced(&words, "Thank, you"), "サンク, you");
    }

    #[test]
    fn a_unit_is_read_only_right_after_a_number_and_in_its_own_case() {
        let words = words(&[("mins", "ミンズ")]);
        assert_eq!(replaced(&words, "12kVと30 mphと3min"), "12キロボルトと30マイル毎時と3分");
        assert_eq!(replaced(&words, "kVの表記"), "kVの表記");
        assert_eq!(replaced(&words, "12KVと5kV2"), "12KVと5kV2");
        assert_eq!(replaced(&words, "12mins"), "12ミンズ");
    }

    #[test]
    fn the_longest_word_is_found_and_a_given_one_before_the_dictionarys() {
        let dictionary = words(&[("東京都", "トーキョ'ート"), ("市場", "シジョウ"), ("push", "プッシュ")]);
        let given = words(&[("京都", "キョ'ウト"), ("市場", "イ'チバ"), ("push", "オス")]);
        let (text, spans) = dictionary.find("東京都と京都の市場でpush", &given);
        assert_eq!(text, "東京都と京都の市場でオス");
        assert_eq!(spans, [span(0, 3, "トーキョート", Some(3)), span(4, 6, "キョウト", Some(1)), span(7, 9, "イチバ", Some(1))]);
    }

    #[test]
    fn a_word_of_latin_letters_or_digits_is_found_as_written_and_not_inside_another() {
        let pairs = [("GPT", "ジーピーティー"), ("iPhone15", "アイフォンジューゴ"), ("3月", "サンガツ")];
        assert_eq!(found(&pairs, "GPTとiPhone15は3月").len(), 3);
        assert_eq!(found(&pairs, "gpt、GPTs、GPT4、iPhone150、13月、éGPT"), []);
        assert_eq!(found(&[("gpt", "ジーピーティー")], "GPT"), []);
    }

    #[test]
    fn a_word_with_an_english_word_or_a_unit_in_it_is_kept_as_written() {
        let words = words(&[("push", "プッシュ"), ("push通知", "プッシュツ'ーチ"), ("5kV", "ゴキロ")]);
        let (text, spans) = words.find("push通知とpushと5kVと6 kV", &Words::default());
        assert_eq!(text, "push通知とプッシュと5kVと6キロボルト");
        assert_eq!(spans, [span(0, 6, "プッシュツーチ", Some(4)), span(12, 15, "ゴキロ", None)]);
    }

    #[test]
    fn an_accent_of_an_english_word_is_for_its_kana_in_the_text() {
        let (text, spans) = words(&[("push", "プ'ッシュ")]).find("変更をPUSHした", &Words::default());
        assert_eq!((text.as_str(), spans), ("変更をプッシュした", vec![span(3, 7, "プッシュ", Some(1))]));
    }

    #[test]
    fn only_the_kana_of_a_words_characters_are_replaced() {
        let kana = [("フ", 0), ("カ", 0), ("ズ", 1), ("サ", 2), ("ン", 3)];
        assert_eq!(take_kana(&kana, &[span(0, 2, "フカツ", Some(2))]), ("フカツサン".into(), vec![(0, 9)]));
        assert_eq!(take_kana(&kana[..1], &[span(1, 2, "イ", Some(0))]), ("フイ".into(), vec![(3, 6)]));
    }
}
