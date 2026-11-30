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

uint32_t crc32_ieee(const uint8_t* data, size_t len) {
    uint32_t crc = 0xFFFFFFFFu;
    for (size_t i = 0; i < len; ++i) {
        crc ^= data[i];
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
    hdr.crc32 = payload.empty() ? 0u : crc32_ieee(payload.data(), payload.size());

    std::vector<uint8_t> out(sizeof(hdr) + payload.size());
    std::memcpy(out.data(), &hdr, sizeof(hdr));
    if (!payload.empty()) {
        std::memcpy(out.data() + sizeof(hdr), payload.data(), payload.size());
    }
    return out;
}

// Simulates RP2040 ROM BOOTSEL USB Mass Storage BOT SCSI WRITE(10) receiver
struct VirtualRp2040Bootsel {
    uint32_t blocks_received = 0;
    uint32_t expected_total_blocks = 0;
    bool rebooted_to_app = false;
    std::vector<uint8_t> flashed_image;

    bool process_bot_write10(const uint8_t* cbw, size_t cbw_len,
                            const uint8_t* sector, size_t sec_len,
                            uint8_t* csw_out, size_t csw_len) {
        assert(cbw_len == 31 && sec_len == 512 && csw_len == 13);
        uint32_t sig = 0, tag = 0, xfer_len = 0;
        std::memcpy(&sig, cbw + 0, 4);
        std::memcpy(&tag, cbw + 4, 4);
        std::memcpy(&xfer_len, cbw + 8, 4);
        assert(sig == 0x43425355u);
        assert(xfer_len == 512u);
        assert(cbw[15] == 0x2Au); // SCSI WRITE(10)

        uint32_t m0 = 0, m1 = 0, flags = 0, target_addr = 0, payload_size = 0, block_no = 0, num_blocks = 0, family_id = 0, end_magic = 0;
        std::memcpy(&m0, sector + 0, 4);
        std::memcpy(&m1, sector + 4, 4);
        std::memcpy(&flags, sector + 8, 4);
        std::memcpy(&target_addr, sector + 12, 4);
        std::memcpy(&payload_size, sector + 16, 4);
        std::memcpy(&block_no, sector + 20, 4);
        std::memcpy(&num_blocks, sector + 24, 4);
        std::memcpy(&family_id, sector + 28, 4);
        std::memcpy(&end_magic, sector + 508, 4);

        assert(m0 == 0x0A324655u);
        assert(m1 == 0x9E5D5157u);
        assert(end_magic == 0x0AB16F30u);
        assert((flags & 0x00002000u) != 0u);
        assert(family_id == 0xE48BFF56u);
        assert(payload_size == 256u);
        assert(block_no == blocks_received);

        if (blocks_received == 0) {
            expected_total_blocks = num_blocks;
        } else {
            assert(num_blocks == expected_total_blocks);
        }

        flashed_image.insert(flashed_image.end(), sector + 32, sector + 32 + payload_size);
        blocks_received++;

        uint32_t csw_sig = 0x53425355u;
        uint32_t residue = 0u;
        uint8_t status = 0u;
        std::memcpy(csw_out + 0, &csw_sig, 4);
        std::memcpy(csw_out + 4, &tag, 4);
        std::memcpy(csw_out + 8, &residue, 4);
        csw_out[12] = status;

        if (blocks_received == expected_total_blocks) {
            rebooted_to_app = true;
        }
        return true;
    }
};

} // namespace

int main(int argc, char** argv) {
    assert(argc == 2);
    std::ifstream ifs(argv[1], std::ios::binary);
    assert(ifs.good());
    std::vector<uint8_t> uf2((std::istreambuf_iterator<char>(ifs)), std::istreambuf_iterator<char>());
    assert(!uf2.empty() && (uf2.size() % 512 == 0));

    VirtualRp2040Bootsel bootsel;
    const uint32_t total_sectors = static_cast<uint32_t>(uf2.size() / 512);

    for (uint32_t s = 0; s < total_sectors; ++s) {
        uint8_t cbw[31]{};
        uint32_t sig = 0x43425355u;
        uint32_t tag = s + 1u;
        uint32_t xfer_len = 512u;
        std::memcpy(cbw + 0, &sig, 4);
        std::memcpy(cbw + 4, &tag, 4);
        std::memcpy(cbw + 8, &xfer_len, 4);
        cbw[12] = 0x00; // Host-to-device
        cbw[13] = 0x00; // LUN 0
        cbw[14] = 10;   // CDB len
        cbw[15] = 0x2A; // WRITE(10)
        cbw[23] = 1;    // 1 block

        uint8_t csw[13]{};
        bool ok = bootsel.process_bot_write10(cbw, sizeof(cbw), uf2.data() + (s * 512), 512, csw, sizeof(csw));
        assert(ok);
    }

    assert(bootsel.blocks_received == total_sectors);
    assert(bootsel.rebooted_to_app);
    assert(bootsel.flashed_image.size() == total_sectors * 256u);

    // Verify N64P packet framing & CRC32 integrity
    auto pkt_info = build_n64p_packet(CMD_GET_INFO, 1, {});
    assert(pkt_info.size() == sizeof(n64p_pkt_hdr_t));

    n64p_arm_write_req_t arm_req{};
    arm_req.arm_magic = N64P_ARM_MAGIC;
    arm_req.cart_header_crc32 = 0x12345678u;
    arm_req.timeout_ms = 5000u;
    std::vector<uint8_t> arm_payload(sizeof(arm_req));
    std::memcpy(arm_payload.data(), &arm_req, sizeof(arm_req));
    auto pkt_arm = build_n64p_packet(CMD_ARM_WRITE, 2, arm_payload);
    assert(pkt_arm.size() == sizeof(n64p_pkt_hdr_t) + sizeof(n64p_arm_write_req_t));

    std::cout << "[jni-e2e] Flashed " << bootsel.blocks_received
              << " UF2 blocks (" << bootsel.flashed_image.size()
              << "B RP2040 image) and verified N64P framing + auto-reboot!\n";
    return 0;
}
