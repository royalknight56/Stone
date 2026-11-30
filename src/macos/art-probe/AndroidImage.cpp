#include "Image.h"
#include <miniz.h>
#include <fstream>

namespace stone::image {
fs::path Path(std::string_view text)
{
    return fs::path(text);
}

Image OpenFile(const fs::path& path)
{
    auto input = std::make_shared<std::ifstream>(path, std::ios::binary);
    Require(bool(*input), "Could not open image: " + Utf8(path));
    const auto size = fs::file_size(path);
    Require(size > 0 && size <= (1ull << 40), "Invalid image size");
    return {[input](int64_t offset, std::span<uint8_t> output) {
                input->seekg(offset);
                input->read(reinterpret_cast<char*>(output.data()), output.size());
                Require(bool(*input), "Could not read image");
            },
            static_cast<int64_t>(size)};
}
}

namespace stone::macos {
namespace {
using namespace image;

Bytes ReadArchiveFile(View bytes, const char* name)
{
    struct Archive {
        mz_zip_archive reader{};

        ~Archive()
        {
            if (reader.m_pState)
                mz_zip_reader_end(&reader);
        }
    } archive;

    Require(mz_zip_reader_init_mem(&archive.reader, bytes.data(), bytes.size(), 0), "Could not open ART APEX archive");
    const auto index = mz_zip_reader_locate_file(&archive.reader, name, nullptr, MZ_ZIP_FLAG_CASE_SENSITIVE);
    mz_zip_archive_file_stat entry{};
    Require(index >= 0 && mz_zip_reader_file_stat(&archive.reader, index, &entry),
            std::string("Missing APEX entry: ") + name);
    Require(entry.m_uncomp_size && entry.m_uncomp_size <= (256ull << 20), "Invalid APEX entry size");

    Bytes result(entry.m_uncomp_size);
    Require(mz_zip_reader_extract_to_mem(&archive.reader, index, result.data(), result.size(), 0),
            std::string("Could not extract APEX entry: ") + name);
    return result;
}
}

image::Bytes ReadArtFromImage(const image::fs::path& path)
{
    using namespace image;

    const auto system = OpenPartition(OpenSystem(OpenFile(path)));
    const auto compressed = system->Read("apex", "com.android.art.capex");
    Require(!compressed.empty(), "Expected the Android API 34 ARM64 default image with com.android.art.capex");
    const auto apex = ReadArchiveFile(compressed, "original_apex");
    const auto payload = ReadArchiveFile(apex, "apex_payload.img");
    auto partition = OpenPartition(Image(
        [&payload](int64_t at, std::span<uint8_t> output) {
            std::memcpy(output.data(), payload.data() + at, output.size());
        },
        static_cast<int64_t>(payload.size())));
    return partition->Read("lib64", "libart.so");
}
}
