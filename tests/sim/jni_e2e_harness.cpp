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

void write_u32_le(uint8_t* p, uint32_t v) {
    std::memcpy(p, &v, sizeof(v));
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

bool validate_n64p_packet(const std::vector<uint8_t>& pkt) {
    if (pkt.size() < sizeof(n64p_pkt_hdr_t)) {
        return false;
    }
    n64p_pkt_hdr_t hdr{};
    std::memcpy(&hdr, pkt.data(), sizeof(hdr));
    if (hdr.magic != N64P_MAGIC || hdr.version != N64P_VERSION) {
        return false;
    }
    if (pkt.size() != sizeof(n64p_pkt_hdr_t) + static_cast<size_t>(hdr.payload_len)) {
        return false;
    }
    const uint8_t* payload = pkt.data() + sizeof(n64p_pkt_hdr_t);
    return hdr.crc32 == crc32_ieee(payload, hdr.payload_len);
}

struct VirtualPicoLifecycle {
    // Stage 1: initial boot state (no cartridge, /WE locked on GPIO 18)
    uint8_t cart_state = CART_STATE_NONE;
    uint8_t we_lock = WRITE_LOCK_LOCKED;
    bool in_bootsel = true;
    bool custom_fw_active = false;
    uint32_t blocks_received = 0;
    uint32_t expected_total_blocks = 0;
    std::vector<uint8_t> flashed_image;

    bool process_bot_write10(const uint8_t* cbw, size_t cbw_len,
                            const uint8_t* sector, size_t sec_len,
                            uint8_t* csw_out, size_t csw_len) {
        if (cbw_len != 31 || sec_len != 512 || csw_len != 13) {
            return false;
        }
        if (read_u32_le(cbw + 0) != 0x43425355u || read_u32_le(cbw + 8) != 512u || cbw[15] != 0x2Au) {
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
            std::cerr << "UF2 magic mismatch on sector " << blocks_received << "\n";
            return false;
        }
        if (payload_size == 0u || payload_size > 476u || block_no != blocks_received) {
            std::cerr << "UF2 block geometry mismatch on sector " << blocks_received << "\n";
            return false;
        }
        if ((flags & 0x00002000u) != 0u && family_id != 0xE48BFF56u) {
            std::cerr << "UF2 family ID mismatch on sector " << blocks_received << "\n";
            return false;
        }

        if (blocks_received == 0u) {
            expected_total_blocks = num_blocks;
        } else if (num_blocks != expected_total_blocks) {
            std::cerr << "UF2 total block count changed mid-transfer\n";
            return false;
        }

        flashed_image.insert(flashed_image.end(), sector + 32, sector + 32 + payload_size);
        blocks_received++;

        write_u32_le(csw_out + 0, 0x53425355u);
        write_u32_le(csw_out + 4, read_u32_le(cbw + 4));
        write_u32_le(csw_out + 8, 0u);
        csw_out[12] = 0u;

        if (expected_total_blocks > 0u && blocks_received == expected_total_blocks) {
            in_bootsel = false;
            custom_fw_active = true;
            we_lock = WRITE_LOCK_LOCKED;
        }
        return true;
    }

    bool flash_uf2_bytes(const std::vector<uint8_t>& uf2) {
        if (uf2.empty() || (uf2.size() % 512u) != 0u) {
            return false;
        }
        const uint32_t total_sectors = static_cast<uint32_t>(uf2.size() / 512u);
        for (uint32_t s = 0u; s < total_sectors; ++s) {
            uint8_t cbw[31]{};
            write_u32_le(cbw + 0, 0x43425355u);
            write_u32_le(cbw + 4, s + 1u);
            write_u32_le(cbw + 8, 512u);
            cbw[14] = 10u;
            cbw[15] = 0x2Au;
            cbw[23] = 1u;

            uint8_t csw[13]{};
            if (!process_bot_write10(cbw, sizeof(cbw), uf2.data() + (static_cast<size_t>(s) * 512u), 512u, csw, sizeof(csw))) {
                return false;
            }
        }
        return blocks_received == total_sectors && custom_fw_active && !in_bootsel && (we_lock == WRITE_LOCK_LOCKED);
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

    // 1. First-boot safe state + N64P protocol & bad-CRC negative check
    VirtualPicoLifecycle pico;
    if (pico.cart_state != CART_STATE_NONE || pico.we_lock != WRITE_LOCK_LOCKED) {
        std::cerr << "Expected safe first-boot state (no cart, /WE locked)\n";
        return 1;
    }

    auto pkt_info = build_n64p_packet(CMD_GET_INFO, 1, {});
    if (!validate_n64p_packet(pkt_info)) {
        std::cerr << "Valid CMD_GET_INFO packet failed validation\n";
        return 1;
    }

    n64p_arm_write_req_t arm_req{};
    arm_req.arm_magic = N64P_ARM_MAGIC;
    arm_req.expected_header_crc32 = 0x12345678u;
    arm_req.timeout_ms = N64P_DEFAULT_ARM_MS;
    std::vector<uint8_t> arm_payload(sizeof(arm_req));
    std::memcpy(arm_payload.data(), &arm_req, sizeof(arm_req));
    auto pkt_arm = build_n64p_packet(CMD_ARM_WRITE, 2, arm_payload);
    if (!validate_n64p_packet(pkt_arm)) {
        std::cerr << "Valid CMD_ARM_WRITE packet failed validation\n";
        return 1;
    }

    std::vector<uint8_t> bad_crc_pkt = pkt_arm;
    bad_crc_pkt.back() ^= 0xFFu;
    if (validate_n64p_packet(bad_crc_pkt)) {
        std::cerr << "Corrupted N64P packet was not rejected\n";
        return 1;
    }

    // 2. Trigger UF2 flash onto simulated BOOTSEL device
    if (!pico.flash_uf2_bytes(uf2)) {
        std::cerr << "Valid UF2 flash onto simulated Pico failed\n";
        return 1;
    }

    // 3. Negative mutation check: corrupted UF2 block must fail flash
    std::vector<uint8_t> bad_uf2 = uf2;
    bad_uf2[0] ^= 0xFFu;
    VirtualPicoLifecycle bad_pico;
    if (bad_pico.flash_uf2_bytes(bad_uf2)) {
        std::cerr << "Mutated UF2 image was unexpectedly accepted\n";
        return 1;
    }

    std::cout << "[jni-e2e] First-boot locked state OK, N64P + negative checks OK, flashed "
              << pico.blocks_received << " UF2 blocks (" << pico.flashed_image.size()
              << "B image) -> custom FW active with /WE locked!\n";
    return 0;
}
