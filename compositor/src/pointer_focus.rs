//! What the seat's pointer and touch points are on: a `wl_surface`, and the
//! X11 window behind it if there is one.
//!
//! Pointer and touch events only need the surface. Drags need the window:
//! X11 apps have a drag protocol of their own (XDND), which smithay's
//! `X11Surface` target speaks.

use std::borrow::Cow;
use std::sync::Arc;

use smithay::input::dnd::{DndFocus, OfferData, Source};
use smithay::input::pointer::{
    AxisFrame, ButtonEvent, GestureHoldBeginEvent, GestureHoldEndEvent, GesturePinchBeginEvent,
    GesturePinchEndEvent, GesturePinchUpdateEvent, GestureSwipeBeginEvent, GestureSwipeEndEvent,
    GestureSwipeUpdateEvent, MotionEvent, PointerTarget, RelativeMotionEvent,
};
use smithay::input::touch::{self, TouchTarget};
use smithay::input::Seat;
use smithay::reexports::wayland_server::protocol::wl_surface::WlSurface;
use smithay::reexports::wayland_server::DisplayHandle;
use smithay::utils::{IsAlive, Logical, Point, Serial};
use smithay::wayland::seat::WaylandFocus;
use smithay::wayland::selection::data_device::WlOfferData;
use smithay::xwayland::xwm::XwmOfferData;
use smithay::xwayland::X11Surface;

use crate::compositor::TawcState;
use crate::keyboard_focus::KeyboardFocus;

#[derive(Clone, Debug, PartialEq)]
pub struct PointerFocus {
    pub surface: WlSurface,
    pub x11: Option<X11Surface>,
}

/// Popup grabs point the pointer at what they point the keyboard at.
impl From<KeyboardFocus> for PointerFocus {
    fn from(focus: KeyboardFocus) -> Self {
        Self { surface: focus.surface, x11: focus.x11 }
    }
}

impl IsAlive for PointerFocus {
    fn alive(&self) -> bool {
        self.surface.alive()
    }
}

impl WaylandFocus for PointerFocus {
    fn wl_surface(&self) -> Option<Cow<'_, WlSurface>> {
        Some(Cow::Borrowed(&self.surface))
    }
}

/// Every event goes to the surface.
macro_rules! to_surface {
    ($target:ident { $($event:ident($($arg:ident: $ty:ty),*);)* }) => {
        impl $target<TawcState> for PointerFocus {
            $(fn $event(&self, seat: &Seat<TawcState>, data: &mut TawcState $(, $arg: $ty)*) {
                $target::$event(&self.surface, seat, data $(, $arg)*)
            })*
        }
    };
}

to_surface!(PointerTarget {
    enter(event: &MotionEvent);
    motion(event: &MotionEvent);
    relative_motion(event: &RelativeMotionEvent);
    button(event: &ButtonEvent);
    axis(frame: AxisFrame);
    frame();
    leave(serial: Serial, time: u32);
    gesture_swipe_begin(event: &GestureSwipeBeginEvent);
    gesture_swipe_update(event: &GestureSwipeUpdateEvent);
    gesture_swipe_end(event: &GestureSwipeEndEvent);
    gesture_pinch_begin(event: &GesturePinchBeginEvent);
    gesture_pinch_update(event: &GesturePinchUpdateEvent);
    gesture_pinch_end(event: &GesturePinchEndEvent);
    gesture_hold_begin(event: &GestureHoldBeginEvent);
    gesture_hold_end(event: &GestureHoldEndEvent);
});

to_surface!(TouchTarget {
    down(event: &touch::DownEvent, seq: Serial);
    up(event: &touch::UpEvent, seq: Serial);
    motion(event: &touch::MotionEvent, seq: Serial);
    frame(seq: Serial);
    cancel(seq: Serial);
    shape(event: &touch::ShapeEvent, seq: Serial);
    orientation(event: &touch::OrientationEvent, seq: Serial);
});

/// What a drag offers the window it is over.
pub enum Offer<S: Source> {
    Wayland(WlOfferData<S>),
    X11(XwmOfferData<S>),
}

impl<S: Source> Offer<S> {
    fn wayland(&mut self) -> Option<&mut WlOfferData<S>> {
        match self {
            Offer::Wayland(offer) => Some(offer),
            Offer::X11(_) => None,
        }
    }

    fn x11(&mut self) -> Option<&mut XwmOfferData<S>> {
        match self {
            Offer::X11(offer) => Some(offer),
            Offer::Wayland(_) => None,
        }
    }
}

impl<S: Source> OfferData for Offer<S> {
    fn disable(&self) {
        match self {
            Offer::Wayland(offer) => offer.disable(),
            Offer::X11(offer) => offer.disable(),
        }
    }

    fn drop(&self) {
        match self {
            Offer::Wayland(offer) => offer.drop(),
            Offer::X11(offer) => offer.drop(),
        }
    }

    fn validated(&self) -> bool {
        match self {
            Offer::Wayland(offer) => offer.validated(),
            Offer::X11(offer) => offer.validated(),
        }
    }
}

/// An offer comes back to the focus that made it, so it is always of the
/// matching kind.
impl DndFocus<TawcState> for PointerFocus {
    type OfferData<S>
        = Offer<S>
    where
        S: Source;

    fn enter<S: Source>(
        &self,
        data: &mut TawcState,
        dh: &DisplayHandle,
        source: Arc<S>,
        seat: &Seat<TawcState>,
        location: Point<f64, Logical>,
        serial: &Serial,
    ) -> Option<Offer<S>> {
        match &self.x11 {
            Some(x11) => DndFocus::enter(x11, data, dh, source, seat, location, serial).map(Offer::X11),
            None => DndFocus::enter(&self.surface, data, dh, source, seat, location, serial).map(Offer::Wayland),
        }
    }

    fn motion<S: Source>(
        &self,
        data: &mut TawcState,
        offer: Option<&mut Offer<S>>,
        seat: &Seat<TawcState>,
        location: Point<f64, Logical>,
        time: u32,
    ) {
        match &self.x11 {
            Some(x11) => DndFocus::motion(x11, data, offer.and_then(Offer::x11), seat, location, time),
            None => DndFocus::motion(&self.surface, data, offer.and_then(Offer::wayland), seat, location, time),
        }
    }

    fn leave<S: Source>(&self, data: &mut TawcState, offer: Option<&mut Offer<S>>, seat: &Seat<TawcState>) {
        match &self.x11 {
            Some(x11) => DndFocus::leave(x11, data, offer.and_then(Offer::x11), seat),
            None => DndFocus::leave(&self.surface, data, offer.and_then(Offer::wayland), seat),
        }
    }

    fn drop<S: Source>(&self, data: &mut TawcState, offer: Option<&mut Offer<S>>, seat: &Seat<TawcState>) {
        match &self.x11 {
            Some(x11) => DndFocus::drop(x11, data, offer.and_then(Offer::x11), seat),
            None => DndFocus::drop(&self.surface, data, offer.and_then(Offer::wayland), seat),
        }
    }
}
