//! Window activation for Linux notification taps (notes/notifications.md).
//!
//! A tap mints a token that TAWC hands the app with `ActionInvoked`;
//! the app presents its window with it, and that window's task comes to
//! the front (TAWC's tap trampoline is visible then, so Android allows
//! it). If the app raises nothing within a moment, the fallback fronts
//! the newest window of the process that sent the notification.

use std::time::{Duration, Instant};

use log::info;
use smithay::reexports::wayland_server::Resource;
use smithay::wayland::xdg_activation::XdgActivationToken;

use crate::compositor::TawcState;
use crate::host::ActivityId;

/// Unused tap tokens are dropped after this.
const TOKEN_TTL: Duration = Duration::from_secs(30);

pub struct NotificationToken {
    token: XdgActivationToken,
    pid: i32,
    created: Instant,
}

impl TawcState {
    /// A token for a notification tap from process `pid` (0: unknown).
    pub fn notification_token(&mut self, pid: i32) -> String {
        let expired: Vec<XdgActivationToken> = self
            .notification_tokens
            .iter()
            .filter(|t| t.created.elapsed() >= TOKEN_TTL)
            .map(|t| t.token.clone())
            .collect();
        for token in &expired {
            self.xdg_activation_state.remove_token(token);
        }
        self.notification_tokens.retain(|t| t.created.elapsed() < TOKEN_TTL);
        let token = self.xdg_activation_state.create_external_token(None).0.clone();
        let token_str = token.as_str().to_string();
        self.notification_tokens.push(NotificationToken { token, pid, created: Instant::now() });
        token_str
    }

    /// Consume `token` if it came from a notification tap.
    pub fn take_notification_token(&mut self, token: &XdgActivationToken) -> bool {
        let Some(i) = self.notification_tokens.iter().position(|t| &t.token == token) else {
            return false;
        };
        self.notification_tokens.remove(i);
        true
    }

    /// The tap's grace period is over. If its token went unused, front
    /// the sender's newest window.
    pub fn notification_fallback(&mut self, token: &str) {
        let Some(i) = self.notification_tokens.iter().position(|t| t.token.as_str() == token) else {
            return;
        };
        let entry = self.notification_tokens.remove(i);
        self.xdg_activation_state.remove_token(&entry.token);
        if entry.pid <= 0 {
            return;
        }
        let Some(host) = self.host_of_pid(entry.pid) else {
            return;
        };
        if self.desktop.foreground_host() != Some(&host) {
            info!("notification: fronting the sender's window on {}", host);
            crate::activate_activity_from_native(&host);
        }
    }

    /// Host of the newest root window of `pid`, else of its session.
    fn host_of_pid(&self, pid: i32) -> Option<ActivityId> {
        let sid = crate::launch::session_of(pid);
        let mut same_session = None;
        for toplevel in self.xdg_shell_state.toplevel_surfaces().iter().rev() {
            if toplevel.parent().is_some() {
                continue;
            }
            let surface = toplevel.wl_surface();
            let Some(host) = self.desktop.host_for_surface(surface) else {
                continue;
            };
            if !self.hosts.contains_key(&host) {
                continue;
            }
            let Some(client) = surface.client() else {
                continue;
            };
            let Ok(creds) = client.get_credentials(&self.display_handle) else {
                continue;
            };
            if creds.pid == pid {
                return Some(host);
            }
            if same_session.is_none() && sid.is_some() && crate::launch::session_of(creds.pid) == sid {
                same_session = Some(host);
            }
        }
        same_session
    }
}
