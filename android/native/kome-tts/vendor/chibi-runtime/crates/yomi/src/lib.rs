//! chibi-yomi: the reading and pitch accent of a Japanese sentence, and from them layer 1 of chibi-tts's layout ja-l1-1.
//! The weights stay as the GGUF file stores them, as in chibi-tts.
pub mod layer1;
pub mod layout;
pub mod model;
mod ops;
pub mod words;
