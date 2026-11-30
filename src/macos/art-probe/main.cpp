#include "Image.h"
#include "ElfFormat.h"
#include "ArtHeapWindow.h"
#include <CommonCrypto/CommonDigest.h>
#include <libkern/OSCacheControl.h>
#include <mach/mach.h>
#include <mach/mach_vm.h>
#include <pthread.h>
#include <sys/mman.h>
#include <unistd.h>
#include <array>
#include <cerrno>
#include <iostream>
#include <system_error>

#if !defined(__APPLE__) || !defined(__aarch64__)
#error StoneMacArtProbe requires a native Apple silicon process.
#endif

namespace stone::macos {
image::Bytes ReadArtFromImage(const image::fs::path& path);
}

namespace {
using namespace stone;

// Android SDK system-images;android-34;default;arm64-v8a, revision 2.
constexpr std::array<uint8_t, CC_SHA256_DIGEST_LENGTH> ArtSha256 = {
    0x25, 0x79, 0x1e, 0x95, 0x0e, 0x59, 0xa5, 0xbc, 0x5f, 0x4e, 0xbf, 0x86, 0x38, 0x65, 0x7e, 0x52,
    0xdd, 0x98, 0xd8, 0x4a, 0x74, 0xbf, 0x8a, 0x68, 0x30, 0xf4, 0x2e, 0x45, 0x3b, 0xfc, 0x5b, 0xa0,
};

// In this exact binary the export reads Runtime::instance_ from zeroed .bss.
// That path calls no imported functions and needs no ELF relocations or TLS.
constexpr uint64_t GetCreatedJavaVMs = 0x6a0348;

void CallArtExport(image::View file, size_t pageSize)
{
    image::Require(!file.empty() && file.size() <= UINT32_MAX, "Missing or oversized libart.so");
    std::array<uint8_t, CC_SHA256_DIGEST_LENGTH> digest{};
    CC_SHA256(file.data(), static_cast<CC_LONG>(file.size()), digest.data());
    image::Require(digest == ArtSha256, "libart.so does not match Android API 34 ARM64 default revision 2");

    const auto header = image::Little<elf::Elf64Ehdr>(file, 0);
    std::vector<elf::Elf64Phdr> segments;
    uint64_t end = 0;
    for (uint16_t i = 0; i < header.e_phnum; ++i) {
        const auto segment = image::Little<elf::Elf64Phdr>(file, header.e_phoff + i * header.e_phentsize);
        if (segment.p_type != 1) // PT_LOAD
            continue;
        segments.push_back(segment);
        end = std::max(end, segment.p_vaddr + segment.p_memsz);
    }

    const size_t size = (end + pageSize - 1) / pageSize * pageSize;
    auto* base = static_cast<uint8_t*>(
        mmap(nullptr, size, PROT_READ | PROT_WRITE | PROT_EXEC, MAP_PRIVATE | MAP_ANON | MAP_JIT, -1, 0));
    if (base == MAP_FAILED)
        throw std::system_error(errno, std::generic_category(), "mmap(MAP_JIT)");

    struct Mapping {
        uint8_t* base;
        size_t size;

        ~Mapping()
        {
            munmap(base, size);
        }
    } mapping{base, size};

    pthread_jit_write_protect_np(0);
    for (const auto& segment : segments)
        std::memcpy(base + segment.p_vaddr, file.data() + segment.p_offset, segment.p_filesz);
    sys_icache_invalidate(base, size);
    pthread_jit_write_protect_np(1);

    using Query = int32_t (*)(void**, int32_t, int32_t*);
    auto query = reinterpret_cast<Query>(base + GetCreatedJavaVMs);
    void* vm = nullptr;
    int32_t count = -1;
    const auto result = query(&vm, 1, &count);
    image::Require(result == 0 && count == 0 && vm == nullptr, "Unexpected ART JNI query result");
    std::cout << "Native libart.so JNI_GetCreatedJavaVMs: JNI_OK, count=" << count << std::endl;
}

bool CheckArtHeapAddress(size_t pageSize)
{
    constexpr mach_vm_address_t requested = 0x60000000;
    mach_vm_address_t page = requested;
    const auto result = mach_vm_allocate(mach_task_self(), &page, pageSize, VM_FLAGS_FIXED);
    if (result != KERN_SUCCESS) {
        std::cerr << "Stock ART heap blocked: allocation at 0x" << std::hex << requested << std::dec << " failed ("
                  << mach_error_string(result) << ", " << result << "). ART requires managed objects below 4 GiB.\n";
        return false;
    }
    mach_vm_deallocate(mach_task_self(), page, pageSize);
    std::cout << "Low address allocation succeeded. ART VM creation remains untested.\n";
    return true;
}

void CheckArtHeapWindow(size_t pageSize)
{
    macos::ArtHeapWindow window;
    constexpr uint32_t offset = 0x70000000;
    constexpr uint32_t marker = 42;
    auto* page = window.MakeWritable(offset, pageSize);
    std::memcpy(page, &marker, sizeof(marker));

    const auto reference = window.Encode(page);
    uint32_t loaded{};
    std::memcpy(&loaded, window.Decode(reference), sizeof(loaded));
    image::Require(reference == offset && loaded == marker && window.Encode(nullptr) == 0 &&
                       window.Decode(0) == nullptr,
                   "ART heap reference did not round-trip");
    std::cout << "ART heap window at 0x" << std::hex << macos::ArtHeapWindow::Base << ", 32-bit reference 0x"
              << reference << std::dec << " read " << loaded << '\n';
}
}

int main(int argc, char** argv)
{
    if (argc != 2) {
        std::cerr << "Usage: StoneMacArtProbe <system.img> | --heap-window\n";
        return 1;
    }
    try {
        const auto pageSize = static_cast<size_t>(getpagesize());
        std::cout << "Darwin arm64, page size " << pageSize << '\n';
        if (std::string_view(argv[1]) == "--heap-window") {
            CheckArtHeapWindow(pageSize);
            return 0;
        }
        CallArtExport(stone::macos::ReadArtFromImage(argv[1]), pageSize);
        return CheckArtHeapAddress(pageSize) ? 0 : 2;
    }
    catch (const std::exception& error) {
        std::cerr << "StoneMacArtProbe: " << error.what() << '\n';
        return 1;
    }
}
