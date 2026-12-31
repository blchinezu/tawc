//! The home's places and pages (notes/home.md).

use tawc_integration::adb;
use tawc_integration::helpers::{show_home, show_home_apps, test_init};

fn state() -> String {
    adb::home_state().expect("home-state")
}

#[test]
fn test_places_and_pages() {
    test_init();
    for place in ["running", "distros", "settings", "apps"] {
        show_home(place);
        assert_eq!(state(), format!("place:{place} page:{place} runs:0"));
    }

    // A page goes to its place, and Back leads to what the place shows.
    show_home("troubleshooting");
    assert_eq!(state(), "place:settings page:troubleshooting runs:0");
    adb::shell("input keyevent 4").expect("back");
    std::thread::sleep(std::time::Duration::from_millis(500));
    assert_eq!(state(), "place:settings page:settings runs:0");
    show_home_apps();
}
