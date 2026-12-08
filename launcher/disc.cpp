#include "disc.h"

#include <algorithm>
#include <cstdio>
#include <cstring>
#include <fstream>

namespace fs = std::filesystem;
using install::Utf8;
using install::FromUtf8;

namespace
{
    constexpr uint64_t kSector = 2048;
    constexpr char kMagic[] = "MICROSOFT*XBOX*MEDIA";
    constexpr int kMaxDepth = 12;
    constexpr size_t kMaxFiles = 200000;

    // XDVDFS. The volume descriptor is in sector 32 of the game partition,
    // which starts at one of a few offsets depending on how the disc was dumped
    // (a full dump carries the video partition first).
    class Image final : public install::Source
    {
    public:
        bool Open(const fs::path& path, std::string& error)
        {
            file_.open(path, std::ios::binary);
            if (!file_) { error = "cannot open " + Utf8(path); return false; }
            file_.seekg(0, std::ios::end);
            const auto endPos = file_.tellg();
            if (endPos <= 0) { error = "empty disc image"; return false; }
            imageSize_ = uint64_t(endPos);
            file_.seekg(0, std::ios::beg);

            for (uint64_t base : { 0x0ull, 0xFD90000ull, 0x2080000ull, 0x18300000ull, 0x18310000ull })
            {
                char magic[20];
                if (ReadAt(base + 32 * kSector, magic, 20) && std::memcmp(magic, kMagic, 20) == 0)
                {
                    base_ = base;
                    break;
                }
                if (base == 0x18310000ull) { error = "not an Xbox 360 disc image"; return false; }
            }

            uint8_t volume[kSector];
            if (!ReadAt(base_ + 32 * kSector, volume, kSector)) { error = "the disc image is cut short"; return false; }
            const uint32_t rootSector = Le32(volume + 0x14), rootSize = Le32(volume + 0x18);
            if (rootSize == 0 || rootSize > 32 * 1024 * 1024 ||
                base_ + uint64_t(rootSector) * kSector > imageSize_ ||
                rootSize > imageSize_ - (base_ + uint64_t(rootSector) * kSector))
            {
                error = "the disc image has invalid root directory metadata";
                return false;
            }

            std::vector<uint8_t> root(rootSize);
            if (!ReadAt(base_ + rootSector * kSector, root.data(), root.size()))
            {
                error = "the disc image is cut short";
                return false;
            }
            Walk(root, "", 0);
            if (files_.empty()) { error = "the disc image has no files"; return false; }
            return true;
        }

        const std::vector<File>& Files() const override { return files_; }

        bool Read(const File& file, uint64_t offset, void* out, size_t size) override
        {
            if (offset > file.size || size > file.size - offset) return false;
            if (file.offset > imageSize_ || file.size > imageSize_ - file.offset) return false;
            return ReadAt(file.offset + offset, out, size);
        }

    private:
        static uint32_t Le32(const uint8_t* p) { return uint32_t(p[0]) | uint32_t(p[1]) << 8 | uint32_t(p[2]) << 16 | uint32_t(p[3]) << 24; }
        static uint16_t Le16(const uint8_t* p) { return uint16_t(p[0] | p[1] << 8); }

        bool ReadAt(uint64_t at, void* out, size_t size)
        {
            if (at > imageSize_ || size > imageSize_ - at) return false;
            file_.clear();
            file_.seekg(std::streamoff(at));
            file_.read(static_cast<char*>(out), std::streamsize(size));
            return size_t(file_.gcount()) == size;
        }

        // A directory is a binary tree of entries at 4-byte offsets:
        // { left u16, right u16, sector u32, size u32, attributes u8, name length u8, name }.
        // Every file is kept, with its path from the root ("data/file.bin"); a subdirectory is
        // read and walked in turn, to a depth and a file count that stop a damaged image.
        void Walk(const std::vector<uint8_t>& dir, const std::string& prefix, int depth)
        {
            std::vector<uint32_t> pending{ 0 }, seen;
            while (!pending.empty() && files_.size() < kMaxFiles)
            {
                const uint32_t at = pending.back() * 4;
                pending.pop_back();
                if (std::find(seen.begin(), seen.end(), at) != seen.end() || at + 14 > dir.size()) continue;
                seen.push_back(at);
                const uint8_t* e = dir.data() + at;
                const uint16_t left = Le16(e), right = Le16(e + 2);
                if (left == 0xFFFF) continue;
                if (left) pending.push_back(left);
                if (right) pending.push_back(right);
                const uint8_t attributes = e[12], length = e[13];
                if (at + 14 + length > dir.size()) continue;

                std::string name(reinterpret_cast<const char*>(e + 14), length);
                if (name.empty() || name == "." || name == ".." ||
                    name.find('/') != std::string::npos || name.find('\\') != std::string::npos)
                    continue;

                const uint32_t sector = Le32(e + 4), size = Le32(e + 8);
                const uint64_t offset = base_ + uint64_t(sector) * kSector;
                if (offset > imageSize_ || size > imageSize_ - offset) continue;

                if (attributes & 0x10)    // a directory
                {
                    if (depth >= kMaxDepth || size == 0 || size > 32 * 1024 * 1024) continue;
                    std::vector<uint8_t> sub(size);
                    if (!ReadAt(offset, sub.data(), sub.size())) continue;
                    Walk(sub, prefix + name + "/", depth + 1);
                    continue;
                }
                files_.push_back({ prefix + name, size, offset });
            }
        }

        std::ifstream file_;
        uint64_t base_ = 0;
        uint64_t imageSize_ = 0;
        std::vector<File> files_;
    };

    // A disc already extracted: every file in the folder, with its path below it.
    class Folder final : public install::Source
    {
    public:
        bool Open(const fs::path& path, std::string& error)
        {
            root_ = path;
            std::error_code ec;
            fs::recursive_directory_iterator it(path, fs::directory_options::skip_permission_denied, ec), end;
            for (; !ec && it != end && files_.size() < kMaxFiles; it.increment(ec))
            {
                std::error_code entryError;
                if (!it->is_regular_file(entryError)) continue;
                const fs::path relative = fs::relative(it->path(), path, entryError);
                if (entryError || relative.empty()) continue;
                files_.push_back({ Utf8(relative), it->file_size(entryError), 0 });
            }
            if (files_.empty()) { error = "cannot read the folder " + Utf8(path); return false; }
            return true;
        }

        const std::vector<File>& Files() const override { return files_; }

        bool Read(const File& file, uint64_t offset, void* out, size_t size) override
        {
            if (open_ != file.name)
            {
                stream_ = std::ifstream(root_ / install::FromUtf8(file.name), std::ios::binary);
                open_ = file.name;
            }
            stream_.clear();
            stream_.seekg(std::streamoff(offset));
            stream_.read(static_cast<char*>(out), std::streamsize(size));
            return size_t(stream_.gcount()) == size;
        }

    private:
        fs::path root_;
        std::vector<File> files_;
        std::ifstream stream_;
        std::string open_;
    };

    bool SameName(const std::string& a, const std::string& b)
    {
        return a.size() == b.size() &&
               std::equal(a.begin(), a.end(), b.begin(), [](char x, char y) { return std::tolower(x) == std::tolower(y); });
    }
}

const install::Source::File* install::Source::Find(const std::string& name) const
{
    for (const File& file : Files())
        if (SameName(file.name, name)) return &file;
    return nullptr;
}

bool install::Source::ReadAll(const File& file, std::vector<uint8_t>& out)
{
    out.resize(file.size);
    return Read(file, 0, out.data(), out.size());
}

std::unique_ptr<install::Source> install::Source::Open(const fs::path& path, std::string& error)
{
    std::error_code ec;
    if (fs::is_directory(path, ec))
    {
        auto folder = std::make_unique<Folder>();
        if (!folder->Open(path, error)) return nullptr;
        return folder;
    }
    if (!fs::is_regular_file(path, ec)) { error = Utf8(path) + " is neither a disc image nor a folder"; return nullptr; }
    auto image = std::make_unique<Image>();
    if (!image->Open(path, error)) return nullptr;
    return image;
}
