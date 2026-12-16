#pragma once

// TAWC's stand-in for prometheus-cpp-lite's save_to_file.h (build.rs puts
// this directory first on the include path). The original SaveToFile
// starts a thread in its constructor that wakes 100 times per period to
// write a metrics file. The core defines one as a global (node/Metrics.cpp),
// so merely loading the library kept a thread waking every 10 ms for the
// life of the app, ZeroTier in use or not. Nothing here reads that file:
// same interface, no thread, no file.

#include <chrono>
#include <memory>
#include <string>

#include <prometheus/registry.h>
#include <prometheus/text_serializer.h>

namespace prometheus {
  class SaveToFile {
  public:
    SaveToFile() = default;
    SaveToFile(std::shared_ptr<Registry>&, const std::chrono::seconds&, const std::string&) {}

    void stop() {}
    void restart() {}
    void set_delay(const std::chrono::seconds&) {}
    bool set_out_file(const std::string&) { return false; }
    void set_registry(std::shared_ptr<Registry>&) {}
  };
}
