//! Process-owned retained PCM, verified outputs, and the saved recording library.
//! Call blocking operations on storage workers. Keep one save coordinator and one
//! library per process; buffer directory admission also excludes other store instances.
mod wire;
mod filesystem;
mod retention;
mod chunks;
mod pins;
mod media;
mod journal;
mod library;
mod catalog;
mod catalog_recovery;
mod save;

#[cfg(test)]
mod regression_support;
#[cfg(test)]
mod regression_catalog;
#[cfg(test)]
mod regression_journal;
#[cfg(test)]
mod regression_gap;
#[cfg(test)]
mod regression_move;
#[cfg(test)]
mod regression_selection;

pub use chunks::*;
pub use catalog::*;
pub use catalog_recovery::FrozenCatalog;
pub use journal::*;
pub use library::*;
pub use media::*;
pub use retention::*;
pub use save::*;

use std::io;
fn invalid(message: &'static str) -> io::Error { io::Error::new(io::ErrorKind::InvalidData, message) }
fn changed(message: &'static str) -> io::Error { io::Error::other(message) }
fn busy(message: &'static str) -> io::Error { io::Error::new(io::ErrorKind::WouldBlock, message) }
