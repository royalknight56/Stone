#include "ArtHeapWindow.h"
#include <mach/mach.h>
#include <mach/mach_vm.h>
#include <unistd.h>
#include <stdexcept>
#include <string>

namespace stone::macos {
ArtHeapWindow::ArtHeapWindow() : pageSize_(static_cast<size_t>(getpagesize()))
{
    mach_vm_address_t address = Base;
    const auto result = mach_vm_map(mach_task_self(), &address, Size, 0, VM_FLAGS_FIXED, MACH_PORT_NULL, 0, false,
                                    VM_PROT_NONE, VM_PROT_READ | VM_PROT_WRITE, VM_INHERIT_NONE);
    if (result != KERN_SUCCESS)
        throw std::runtime_error(std::string("Could not reserve ART heap window: ") + mach_error_string(result));
}

ArtHeapWindow::~ArtHeapWindow()
{
    mach_vm_deallocate(mach_task_self(), Base, Size);
}

void* ArtHeapWindow::MakeWritable(uint32_t offset, size_t size) const
{
    // Offset zero represents null. Keep the first host page inaccessible.
    if (offset < pageSize_ || offset % pageSize_ || !size || size % pageSize_ || size > Size - offset)
        throw std::invalid_argument("ART heap mapping must cover whole pages inside the window beyond the null page");
    const auto address = Base + offset;
    const auto result = mach_vm_protect(mach_task_self(), address, size, false, VM_PROT_READ | VM_PROT_WRITE);
    if (result != KERN_SUCCESS)
        throw std::runtime_error(std::string("Could not map ART heap pages: ") + mach_error_string(result));
    return reinterpret_cast<void*>(address);
}

uint32_t ArtHeapWindow::Encode(const void* address) const
{
    if (!address)
        return 0;
    const auto value = reinterpret_cast<uintptr_t>(address);
    if (value < Base + pageSize_ || value >= Base + Size)
        throw std::invalid_argument("ART object address is outside the heap window");
    return static_cast<uint32_t>(value - Base);
}

void* ArtHeapWindow::Decode(uint32_t reference) const noexcept
{
    return reference ? reinterpret_cast<void*>(Base + reference) : nullptr;
}
}
