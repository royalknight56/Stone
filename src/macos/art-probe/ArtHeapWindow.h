#pragma once

#include <cstddef>
#include <cstdint>

namespace stone::macos {
class ArtHeapWindow {
public:
    // Match ART_HEAP_REFERENCE_BASE in the patched Android ART build.
    static constexpr uintptr_t Base = 0x0000010000000000;
    static constexpr size_t Size = size_t{1} << 32;

    ArtHeapWindow();
    ~ArtHeapWindow();
    ArtHeapWindow(const ArtHeapWindow&) = delete;
    ArtHeapWindow& operator=(const ArtHeapWindow&) = delete;

    void* MakeWritable(uint32_t offset, size_t size) const;
    uint32_t Encode(const void* address) const;
    void* Decode(uint32_t reference) const noexcept;

private:
    size_t pageSize_;
};
}
