//! How much a client may send ahead of the programs that use it.
//!
//! russh gives a client new room when its data arrives, not when it is used,
//! and stops the whole connection when a channel's queue is full, output
//! included. A program that answers while it reads (`ssh ... cat`) then hangs
//! for good: it can't write before the connection goes on, and that waits
//! for it to read. So the queue is too long to fill, and the limit is here:
//! first the client gets little room, then each message waits a little,
//! while the output goes on in between.

use std::collections::HashMap;
use std::pin::Pin;
use std::sync::{Arc, Mutex};
use std::task::{Context, Poll};
use std::time::Duration;

use tokio::io::{AsyncRead, AsyncWrite, ReadBuf};
use tokio::sync::Notify;

/// What a client may send before it has to wait for more room. With russh's
/// 2 MB an upload got no further than about 0.9 MB per round trip.
pub const WINDOW: u32 = 4 << 20;
/// russh's own limit, in messages. Only tiny ones get there.
pub const QUEUE: usize = 1 << 16;
/// Waiting data of a channel that has the client slow down.
const HIGH: i64 = WINDOW as i64;
/// Here the connection does stop, or memory would grow without end.
const FULL: i64 = 4 * HIGH;
/// Room while slowed down: russh renews it at half, which still fits the
/// largest message. Some clients wait until one does.
const LITTLE: u32 = 64 * 1024;

/// One connection's channels and what waits in each.
#[derive(Default)]
pub struct Flow {
    waiting: Mutex<HashMap<u32, i64>>,
    used: Notify,
}

impl Flow {
    /// For the reader of a channel, which reports what it used.
    pub fn open(self: &Arc<Self>, channel: impl Into<u32>) -> Reader {
        let id = channel.into();
        self.waiting.lock().unwrap().insert(id, 0);
        Reader { flow: self.clone(), id }
    }

    /// russh keeps one figure for all channels, so the fullest one decides.
    fn most(&self) -> i64 {
        self.waiting.lock().unwrap().values().copied().max().unwrap_or(0)
    }

    /// The room a client is given next.
    pub fn room(&self) -> u32 {
        if self.most() > HIGH { LITTLE } else { WINDOW }
    }

    /// `n` bytes were queued. Returns when the connection may go on.
    pub async fn arrived(&self, channel: impl Into<u32>, n: usize) {
        if let Some(w) = self.waiting.lock().unwrap().get_mut(&channel.into()) {
            *w += n as i64;
        }
        loop {
            let most = self.most();
            if most <= HIGH {
                return;
            }
            if most < FULL {
                // Longer only once what was on its way must have arrived:
                // among it is the client's word that it takes more output.
                let ms = 1 + ((most - 2 * HIGH).max(0) >> 16) as u64;
                let _ = tokio::time::timeout(Duration::from_millis(ms), self.used.notified()).await;
                return;
            }
            self.used.notified().await;
        }
    }
}

pub struct Reader {
    flow: Arc<Flow>,
    id: u32,
}

impl Reader {
    pub fn used(&self, n: usize) {
        if let Some(w) = self.flow.waiting.lock().unwrap().get_mut(&self.id) {
            *w -= n as i64;
        }
        self.flow.used.notify_one();
    }
}

impl Drop for Reader {
    fn drop(&mut self) {
        self.flow.waiting.lock().unwrap().remove(&self.id);
        self.flow.used.notify_one();
    }
}

/// A channel's stream that reports what is read from it.
pub struct Counted<S> {
    pub stream: S,
    pub reader: Reader,
}

impl<S: AsyncRead + Unpin> AsyncRead for Counted<S> {
    fn poll_read(mut self: Pin<&mut Self>, cx: &mut Context<'_>, buf: &mut ReadBuf<'_>) -> Poll<std::io::Result<()>> {
        let before = buf.filled().len();
        let r = Pin::new(&mut self.stream).poll_read(cx, buf);
        let n = buf.filled().len() - before;
        if n > 0 {
            self.reader.used(n);
        }
        r
    }
}

impl<S: AsyncWrite + Unpin> AsyncWrite for Counted<S> {
    fn poll_write(mut self: Pin<&mut Self>, cx: &mut Context<'_>, buf: &[u8]) -> Poll<std::io::Result<usize>> {
        Pin::new(&mut self.stream).poll_write(cx, buf)
    }

    fn poll_flush(mut self: Pin<&mut Self>, cx: &mut Context<'_>) -> Poll<std::io::Result<()>> {
        Pin::new(&mut self.stream).poll_flush(cx)
    }

    fn poll_shutdown(mut self: Pin<&mut Self>, cx: &mut Context<'_>) -> Poll<std::io::Result<()>> {
        Pin::new(&mut self.stream).poll_shutdown(cx)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use tokio::io::AsyncReadExt;

    async fn returns(f: &Arc<Flow>, id: u32, n: usize) -> bool {
        tokio::time::timeout(Duration::from_millis(400), f.arrived(id, n)).await.is_ok()
    }

    #[tokio::test]
    async fn slows_down_then_stops() {
        let f = Arc::new(Flow::default());
        let (a, _b) = (f.open(1u32), f.open(2u32));
        assert!(returns(&f, 1, HIGH as usize).await);
        assert_eq!(f.room(), WINDOW);
        // One slow channel is enough, and other channels still get through.
        assert!(returns(&f, 1, 1).await);
        assert_eq!(f.room(), LITTLE);
        assert!(returns(&f, 2, 10).await);
        assert!(!returns(&f, 1, (FULL - HIGH) as usize).await);
        // Goes on as soon as enough is used.
        let (g, h) = (f.clone(), f.clone());
        let waits = tokio::spawn(async move { g.arrived(2u32, 1).await });
        tokio::time::sleep(Duration::from_millis(50)).await;
        a.used(1);
        tokio::time::sleep(Duration::from_millis(50)).await;
        assert!(!waits.is_finished());
        a.used(HIGH as usize);
        waits.await.unwrap();
        a.used((FULL - HIGH) as usize);
        assert_eq!(h.room(), WINDOW);
    }

    #[tokio::test]
    async fn a_closed_channel_holds_nobody() {
        let f = Arc::new(Flow::default());
        let (a, _b) = (f.open(1u32), f.open(2u32));
        assert!(!returns(&f, 1, 2 * FULL as usize).await);
        let g = f.clone();
        let waits = tokio::spawn(async move { g.arrived(2u32, 1).await });
        tokio::time::sleep(Duration::from_millis(50)).await;
        assert!(!waits.is_finished());
        drop(a);
        waits.await.unwrap();
        assert_eq!(f.room(), WINDOW);
        // Data for a channel nobody reads any more counts nowhere.
        assert!(returns(&f, 1, 2 * FULL as usize).await);
    }

    #[tokio::test]
    async fn a_stream_reports_what_was_read() {
        let f = Arc::new(Flow::default());
        let data = vec![1u8; HIGH as usize + 1];
        let mut s = Counted { stream: &data[..], reader: f.open(1u32) };
        f.arrived(1u32, data.len()).await;
        assert_eq!(f.room(), LITTLE);
        let mut buf = [0u8; 100];
        s.read_exact(&mut buf).await.unwrap();
        assert_eq!(f.most(), HIGH - 99);
        assert_eq!(f.room(), WINDOW);
    }
}
