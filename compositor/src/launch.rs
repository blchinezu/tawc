//! Reserved launch hosts: a launcher tap opens its `CompositorActivity`
//! (the splash) before the program has a window, and the first matching
//! root window maps into that host instead of spawning a new Activity.
//! See notes/launcher.md ("Launch splash").
//!
//! Matching, strongest first: the window's session id (Wayland client
//! credentials, X11 `_NET_WM_PID`), the launch's xdg-activation token
//! (cross-process handoff), then app_id / WM_CLASS for launches whose
//! session is unknown or gone.

use std::collections::HashSet;
use std::time::{Duration, Instant};

use log::info;
use smithay::reexports::wayland_server::protocol::wl_surface::WlSurface;
use smithay::reexports::wayland_server::{Client, Resource};
use smithay::wayland::xdg_activation::XdgActivationToken;

use crate::compositor::TawcState;
use crate::host::ActivityId;
use crate::launch_match::{self, Candidate, Fact};
use crate::pointer_emulation::Mode;
use crate::scale::WindowScale;

pub struct PendingLaunch {
    /// The splash Activity's id, which is also the launch id.
    pub host: ActivityId,
    pub desktop_id: String,
    pub token: XdgActivationToken,
    pub sid: Option<i32>,
    pub exited: bool,
    /// The entry's pointer emulation override; `None` = global setting.
    pub pointer_emulation: Option<Mode>,
    /// A website: the program is its browser, which other windows share.
    pub site: bool,
    pub window_scale: WindowScale,
    /// Hosts that had a window when it was reserved.
    others: HashSet<ActivityId>,
    /// The user swiped the splash away: its window is closed when it comes.
    pub swiped_at: Option<Instant>,
}

/// The program of a swiped launch exited: a running instance that it handed
/// over to opens the window within this.
const SWIPED_HANDOFF: Duration = Duration::from_secs(15);
/// A swiped launch whose program shows no window for this long never will.
const SWIPED_MAX: Duration = Duration::from_secs(180);

impl PendingLaunch {
    /// When to stop waiting for its window; `None`: the splash decides.
    fn ends_at(&self) -> Option<Instant> {
        let swiped_at = self.swiped_at?;
        Some(swiped_at + if self.exited { SWIPED_HANDOFF } else { SWIPED_MAX })
    }
}

/// Session id (`/proc/<pid>/stat` field 6) of a process.
pub fn session_of(pid: i32) -> Option<i32> {
    let stat = std::fs::read_to_string(format!("/proc/{pid}/stat")).ok()?;
    // comm may hold spaces and parens; the session is 4th after it.
    let rest = &stat[stat.rfind(')')? + 1..];
    rest.split_whitespace().nth(3)?.parse().ok()
}

impl TawcState {
    /// Reserve `host` for a launch and return its activation token.
    pub fn reserve_launch(
        &mut self,
        host: ActivityId,
        desktop_id: String,
        pointer_emulation: Option<Mode>,
        site: bool,
        fullscreen: bool,
        window_scale: WindowScale,
    ) -> String {
        self.release_launch(&host);
        // Started again: now its window is wanted.
        self.pending_launches.retain(|l| l.swiped_at.is_none() || l.desktop_id != desktop_id);
        if fullscreen {
            // Before the program starts, so its window's first configure
            // is already fullscreen. Kotlin preset its own side.
            self.set_host_fullscreen(&host, true);
        }
        let token = self.xdg_activation_state.create_external_token(None).0.clone();
        let token_str = token.as_str().to_string();
        info!("launch {} reserved for {:?}", host, desktop_id);
        self.pending_launches.push(PendingLaunch {
            host,
            desktop_id,
            token,
            sid: None,
            exited: false,
            pointer_emulation,
            site,
            window_scale,
            others: self.window_metadata.keys().cloned().collect(),
            swiped_at: None,
        });
        self.sync_x11_scale();
        token_str
    }

    pub fn update_launch(&mut self, host: &ActivityId, sid: Option<i32>, exited: bool) {
        let Some(launch) = self.pending_launches.iter_mut().find(|l| &l.host == host) else {
            return;
        };
        if sid.is_some() {
            if let (None, Some(sid)) = (launch.sid, sid) {
                crate::launch_boost::start(sid);
            }
            launch.sid = sid;
        }
        launch.exited |= exited;
        if let Some(sid) = sid {
            let mode = launch.pointer_emulation.filter(|_| !launch.site);
            self.set_session_pointer_emulation(sid, mode);
        }
    }

    /// Drop the reservation. The program keeps running; a window it
    /// opens later gets a normal Activity.
    pub fn release_launch(&mut self, host: &ActivityId) {
        if let Some(i) = self.pending_launches.iter().position(|l| &l.host == host) {
            let launch = self.pending_launches.remove(i);
            self.xdg_activation_state.remove_token(&launch.token);
            info!("launch {} released", host);
            self.sync_x11_scale();
        }
        self.launch_first_frame.remove(host);
    }

    /// The user swiped the splash away. The program goes on starting (a
    /// browser stopped half way could lose data); its window is closed.
    pub fn swipe_launch(&mut self, host: &ActivityId) {
        if let Some(launch) = self.pending_launches.iter_mut().find(|l| &l.host == host) {
            launch.swiped_at = Some(Instant::now());
            info!("launch {} swiped away", host);
        }
        self.launch_first_frame.remove(host);
    }

    pub fn swiped_launch_ends(&self) -> Option<Instant> {
        self.pending_launches.iter().filter_map(|l| l.ends_at()).min()
    }

    pub fn forget_swiped_launches(&mut self) {
        let now = Instant::now();
        if self.swiped_launch_ends().is_some_and(|at| at <= now) {
            self.pending_launches.retain(|l| l.ends_at().is_none_or(|at| at > now));
            self.sync_x11_scale();
        }
    }

    pub fn is_launch_token(&self, token: &XdgActivationToken) -> bool {
        self.pending_launches.iter().any(|l| &l.token == token)
    }

    /// Match a root window by its process's session. Off in
    /// single-activity mode, where launches have no host of their own.
    pub fn claim_launch_for_pid(&mut self, pid: i32) -> Option<ActivityId> {
        if self.single_activity_mode || self.pending_launches.is_empty() {
            return None;
        }
        let sid = session_of(pid)?;
        self.claim_launch(&Fact::Session(sid), None)
    }

    pub fn claim_launch_for_client(&mut self, client: &Client) -> Option<ActivityId> {
        if self.pending_launches.is_empty() {
            return None;
        }
        let pid = client.get_credentials(&self.display_handle).ok()?.pid;
        self.claim_launch_for_pid(pid)
    }

    /// `current`: the host the window already has.
    pub fn claim_launch_for_app_id(&mut self, app_id: &str, current: Option<&ActivityId>) -> Option<ActivityId> {
        if self.single_activity_mode {
            return None;
        }
        self.claim_launch(&Fact::AppId(app_id), current)
    }

    pub fn claim_launch_for_token(
        &mut self,
        token: &XdgActivationToken,
        current: Option<&ActivityId>,
    ) -> Option<ActivityId> {
        if self.single_activity_mode {
            return None;
        }
        let i = self.pending_launches.iter().position(|l| &l.token == token)?;
        self.take_launch(i, current)
    }

    fn claim_launch(&mut self, fact: &Fact, current: Option<&ActivityId>) -> Option<ActivityId> {
        let candidates: Vec<Candidate> = self
            .pending_launches
            .iter()
            .map(|l| Candidate { sid: l.sid, exited: l.exited, desktop_id: &l.desktop_id })
            .collect();
        let i = launch_match::find(&candidates, fact, crate::launcher::desktop_id_matches_app_id)?;
        self.take_launch(i, current)
    }

    fn take_launch(&mut self, i: usize, current: Option<&ActivityId>) -> Option<ActivityId> {
        let launch = self.pending_launches.remove(i);
        self.xdg_activation_state.remove_token(&launch.token);
        if launch.swiped_at.is_some() {
            // A program that only raised the window it had: that one stays.
            if current.is_some_and(|host| launch.others.contains(host)) {
                return None;
            }
            info!("launch {} was swiped away: closing its window", launch.host);
            self.gone_hosts.insert(launch.host.clone());
            crate::swiped_window_from_native(&launch.host);
            return Some(launch.host);
        }
        self.launch_first_frame.insert(launch.host.clone());
        if launch.site || launch.pointer_emulation.is_some() {
            self.set_host_pointer_emulation(&launch.host, launch.pointer_emulation);
        }
        info!("launch {} matched", launch.host);
        // Not `sync_x11_scale`: its X11 window counts as open only in a moment.
        crate::launch_matched_from_native(&launch.host);
        Some(launch.host)
    }

    /// Move a root window that already has a host, together with
    /// everything riding on that host, into a matched launch host, and
    /// finish the old Activity. Rare (handoffs, app_id fallback), so the
    /// brief extra Activity is accepted.
    pub fn adopt_into_launch_host(&mut self, root: &WlSurface, launch_host: &ActivityId) {
        let old = self.desktop.assigned_host(root).cloned();
        if old.as_ref() == Some(launch_host) {
            return;
        }
        match &old {
            Some(old) => self.desktop.reassign_host(old, launch_host),
            None => self.desktop.assign_surface_to_host(root.clone(), launch_host.clone()),
        }
        self.send_host_scale(launch_host);
        let focused = self.desktop.foreground_host() == Some(launch_host);
        let shown = self.desktop.host_shown(&self.hosts, launch_host);
        for toplevel in self.wayland_toplevels_for_host(launch_host) {
            if self.configure_toplevel_for_host(&toplevel, launch_host).is_some() {
                crate::event_loop::set_toplevel_host_state(&toplevel, focused, shown);
                toplevel.send_pending_configure();
            }
            if toplevel.wl_surface() == root {
                self.update_wayland_window_metadata(&toplevel);
            }
        }
        crate::xwayland::configure_x11_toplevels_for_hosts(self);
        self.x11_top_host = None;
        self.sync_desktop_hosts();
        self.toplevels_changed = true;
        self.needs_render = true;
        if let Some(old) = old {
            self.finish_host_if_unused(&old);
        }
        info!("adopted {:?} into launch host {}", root.id(), launch_host);
    }

    /// The matched launch host has something to show: a root window with a
    /// committed buffer.
    pub fn launch_host_has_content(&self, host: &ActivityId) -> bool {
        use smithay::backend::renderer::utils::with_renderer_surface_state;
        use smithay::wayland::seat::WaylandFocus;
        let Some(space) = self.desktop.host_space(host) else {
            return false;
        };
        space.elements().any(|window| {
            window.wl_surface().is_some_and(|surface| {
                with_renderer_surface_state(&surface, |s| s.buffer().is_some()).unwrap_or(false)
            })
        })
    }
}
