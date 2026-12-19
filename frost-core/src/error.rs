use thiserror::Error;

/// `frost_rerandomized` re-exports `frost_core`; both report the same `frost_core::Error<C>`.
#[derive(Debug, Error)]
pub enum Error {
    #[error("frost: {0}")]
    Frost(#[from] frost_core::Error<P>),

    #[error("pczt parse: {0}")]
    PcztParse(String),

    #[error("pczt verifier: {0}")]
    PcztVerify(String),

    #[error("pczt signer: {0}")]
    PcztSigner(String),

    #[error("invalid share file: {0}")]
    ShareFile(String),

    #[error("nonce: {0}")]
    Nonce(String),

    #[error("invalid randomizer/rk: {0}")]
    InvalidRandomizer(String),

    #[error("invalid point: {0}")]
    Point(String),

    #[error("io: {0}")]
    Io(#[from] std::io::Error),

    #[error("json: {0}")]
    Json(#[from] serde_json::Error),
}

pub type P = crate::P;
