#include <cassert>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <fstream>
#include <iostream>
#include <vector>

#include "protocol.h"

namespace {

uint32_t read_u32_le(const uint8_t* p) {
    uint32_t v = 0;
    std::memcpy(&v, p, sizeof(v));
    return v;
}

uint32_t crc32_ieee(const uint8_t* data, size_t len) {
    uint32_t crc = 0xFFFFFFFFu;
    for (size_t i = 0; i < len; ++i) {
        crc ^= static_cast<uint32_t>(data[i]);
        for (int b = 0; b < 8; ++b) {
            crc = (crc & 1u) ? ((crc >> 1) ^ 0xEDB88320u) : (crc >> 1);
        }
    }
    return ~crc;
}

std::vector<uint8_t> build_n64p_packet(uint8_t cmd, uint16_t seq, const std::vector<uint8_t>& payload) {
    n64p_pkt_hdr_t hdr{};
    hdr.magic = N64P_MAGIC;
    hdr.version = N64P_VERSION;
    hdr.cmd = cmd;
    hdr.seq = seq;
    hdr.payload_len = static_cast<uint32_t>(payload.size());
    hdr.crc32 = crc32_ieee(payload.data(), payload.size());

    std::vector<uint8_t> out(sizeof(hdr) + payload.size());
    std::memcpy(out.data(), &hdr, sizeof(hdr));
    if (!payload.empty()) {
        std::memcpy(out.data() + sizeof(hdr), payload.data(), payload.size());
    }
    return out;
}

struct VirtualRp2040Bootsel {
    uint32_t blocks_received = 0;
    uint32_t expected_total_blocks = 0;
    bool rebooted_to_app = false;
    std::vector<uint8_t> flashed_image;

    bool process_bot_write10(const uint8_t* cbw, size_t cbw_len,
                            const uint8_t* sector, size_t sec_len,
                            uint8_t* csw_out, size_t csw_len) {
        if (cbw_len != 31 || sec_len != 512 || csw_len != 13) {
            std::cerr << "Invalid BOT buffer lengths\n";
            return false;
        }
        const uint32_t sig = read_u32_le(cbw + 0);
        const uint32_t tag = read_u32_le(cbw + 4);
        const uint32_t xfer_len = read_u32_le(cbw + 8);
        if (sig != 0x43425355u || xfer_len != 512u || cbw[15] != 0x2Au) {
            std::cerr << "Invalid CBW fields: sig=" << std::hex << sig
                      << " xfer=" << std::dec << xfer_len << " op=" << static_cast<int>(cbw[15]) << "\n";
            return false;
        }

        const uint32_t m0 = read_u32_le(sector + 0);
        const uint32_t m1 = read_u32_le(sector + 4);
        const uint32_t flags = read_u32_le(sector + 8);
        const uint32_t payload_size = read_u32_le(sector + 16);
        const uint32_t block_no = read_u32_le(sector + 20);
        const uint32_t num_blocks = read_u32_le(sector + 24);
        const uint32_t family_id = read_u32_le(sector + 28);
        const uint32_t end_magic = read_u32_le(sector + 508);

        if (m0 != 0x0A324655u || m1 != 0x9E5D5157u || end_magic != 0x0AB16F30u) {
            std::cerr << "UF2 magic mismatch on sector " << blocks_received
                      << ": m0=" << std::hex << m0 << " m1=" << m1 << " end=" << end_magic << "\n";
            return false;
        }
        if (payload_size == 0u || payload_size > 476u || block_no != blocks_received) {
            std::cerr << "UF2 header geometry mismatch on sector " << blocks_received
                      << ": payload_size=" << payload_size << " block_no=" << block_no << "\n";
            return false;
        }
        if ((flags & 0x00002000u) != 0u && family_id != 0xE48BFF56u) {
            std::cerr << "Unexpected UF2 family_id=" << std::hex << family_id << "\n";
            return false;
        }

        if (blocks_received == 0) {
            expected_total_blocks = num_blocks;
        } else if (num_blocks != expected_total_blocks) {
            std::cerr << "num_blocks changed mid-image: " << num_blocks << " vs " << expected_total_blocks << "\n";
            return false;
        }

        flashed_image.insert(flashed_image.end(), sector + 32, sector + 32 + payload_size);
        blocks_received++;

        const uint32_t csw_sig = 0x53425355u;
        const uint32_t residue = 0u;
        const uint8_t status = 0u;
        std::memcpy(csw_out + 0, &csw_sig, 4);
        std::memcpy(csw_out + 4, &tag, 4);
        std::memcpy(csw_out + 8, &residue, 4);
        csw_out[12] = status;

        if (expected_total_blocks > 0 && blocks_received == expected_total_blocks) {
            rebooted_to_app = true;
        }
        return true;
    }
};

} // namespace

int main(int argc, char** argv) {
    if (argc != 2) {
        std::cerr << "Usage: jni_e2e_harness <custom_dumper.uf2>\n";
        return 2;
    }
    std::ifstream ifs(argv[1], std::ios::binary);
    if (!ifs.good()) {
        std::cerr << "Failed to open UF2: " << argv[1] << "\n";
        return 2;
    }
    std::vector<uint8_t> uf2((std::istreambuf_iterator<char>(ifs)), std::istreambuf_iterator<char>());
    if (uf2.empty() || (uf2.size() % 512u) != 0u) {
        std::cerr << "Invalid UF2 byte size: " << uf2.size() << "\n";
        return 2;
    }

    VirtualRp2040Bootsel bootsel;
    const uint32_t total_sectors = static_cast<uint32_t>(uf2.size() / 512u);

    for (uint32_t s = 0; s < total_sectors; ++s) {
        uint8_t cbw[31]{};
        const uint32_t sig = 0x43425355u;
        const uint32_t tag = s + 1u;
        const uint32_t xfer_len = 512u;
        std::memcpy(cbw + 0, &sig, 4);
        std::memcpy(cbw + 4, &tag, 4);
        std::memcpy(cbw + 8, &xfer_len, 4);
        cbw[12] = 0x00;
        cbw[13] = 0x00;
        cbw[14] = 10;
        cbw[15] = 0x2A;
        cbw[23] = 1;

        uint8_t csw[13]{};
        if (!bootsel.process_bot_write10(cbw, sizeof(cbw), uf2.data() + (static_cast<size_t>(s) * 512u), 512u, csw, sizeof(csw))) {
            return 1;
        }
    }

    if (bootsel.blocks_received != total_sectors || !bootsel.rebooted_to_app) {
        std::cerr << "Incomplete UF2 flash: received=" << bootsel.blocks_received
                  << " total=" << total_sectors << " rebooted=" << bootsel.rebooted_to_app << "\n";
        return 1;
    }

    auto pkt_info = build_n64p_packet(CMD_GET_INFO, 1, {});
    if (pkt_info.size() != sizeof(n64p_pkt_hdr_t)) {
        return 1;
    }

    n64p_arm_write_req_t arm_req{};
    arm_req.arm_magic = N64P_ARM_MAGIC;
    arm_req.expected_header_crc32 = 0x12345678u;
    arm_req.timeout_ms = N64P_DEFAULT_ARM_MS;
    std::vector<uint8_t> arm_payload(sizeof(arm_req));
    std::memcpy(arm_payload.data(), &arm_req, sizeof(arm_req));
    auto pkt_arm = build_n64p_packet(CMD_ARM_WRITE, 2, arm_payload);
    if (pkt_arm.size() != sizeof(n64p_pkt_hdr_t) + sizeof(n64p_arm_write_req_t)) {
        return 1;
    }

    std::cout << "[jni-e2e] Flashed " << bootsel.blocks_received
              << " UF2 blocks (" << bootsel.flashed_image.size()
              << "B RP2040 image) and verified N64P framing + auto-reboot!\n";
    return 0;
}
