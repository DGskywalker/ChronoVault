// Portable BLAKE3 (hash mode, 32-byte output), written from the BLAKE3 specification.
#include "chronovault.h"
#include <cstring>

namespace {
constexpr uint32_t IV[8] = {0x6A09E667, 0xBB67AE85, 0x3C6EF372, 0xA54FF53A,
                            0x510E527F, 0x9B05688C, 0x1F83D9AB, 0x5BE0CD19};
constexpr int PERM[16] = {2, 6, 3, 10, 7, 0, 4, 13, 1, 11, 12, 5, 9, 14, 15, 8};
constexpr uint32_t CHUNK_START = 1, CHUNK_END = 2, PARENT = 4, ROOT = 8;
constexpr int BLOCK_LEN = 64, CHUNK_LEN = 1024;

inline uint32_t rotr(uint32_t x, int n) { return (x >> n) | (x << (32 - n)); }
inline void g(uint32_t* s, int a, int b, int c, int d, uint32_t x, uint32_t y) {
  s[a] = s[a] + s[b] + x; s[d] = rotr(s[d] ^ s[a], 16);
  s[c] = s[c] + s[d];     s[b] = rotr(s[b] ^ s[c], 12);
  s[a] = s[a] + s[b] + y; s[d] = rotr(s[d] ^ s[a], 8);
  s[c] = s[c] + s[d];     s[b] = rotr(s[b] ^ s[c], 7);
}
inline void round_fn(uint32_t* s, const uint32_t* m) {
  g(s, 0, 4, 8, 12, m[0], m[1]);  g(s, 1, 5, 9, 13, m[2], m[3]);
  g(s, 2, 6, 10, 14, m[4], m[5]); g(s, 3, 7, 11, 15, m[6], m[7]);
  g(s, 0, 5, 10, 15, m[8], m[9]); g(s, 1, 6, 11, 12, m[10], m[11]);
  g(s, 2, 7, 8, 13, m[12], m[13]); g(s, 3, 4, 9, 14, m[14], m[15]);
}
void compress(const uint32_t cv[8], const uint32_t block[16], uint64_t counter, uint32_t block_len,
              uint32_t flags, uint32_t out[16]) {
  uint32_t s[16] = {cv[0], cv[1], cv[2], cv[3], cv[4], cv[5], cv[6], cv[7],
                    IV[0], IV[1], IV[2], IV[3], (uint32_t)counter, (uint32_t)(counter >> 32), block_len, flags};
  uint32_t m[16];
  std::memcpy(m, block, 64);
  for (int r = 0; r < 7; r++) {
    round_fn(s, m);
    if (r < 6) { uint32_t t[16]; for (int i = 0; i < 16; i++) t[i] = m[PERM[i]]; std::memcpy(m, t, 64); }
  }
  for (int i = 0; i < 8; i++) { out[i] = s[i] ^ s[i + 8]; out[i + 8] = s[i + 8] ^ cv[i]; }
}
inline void load_block(const uint8_t* bytes, uint32_t len, uint32_t out[16]) {
  uint8_t buf[64] = {0};
  std::memcpy(buf, bytes, len);
  for (int i = 0; i < 16; i++)
    out[i] = (uint32_t)buf[4 * i] | ((uint32_t)buf[4 * i + 1] << 8) | ((uint32_t)buf[4 * i + 2] << 16) | ((uint32_t)buf[4 * i + 3] << 24);
}
struct Output { uint32_t cv[8]; uint32_t block[16]; uint64_t counter; uint32_t block_len; uint32_t flags; };
void chaining_value(const Output& o, uint32_t out[8]) { uint32_t f[16]; compress(o.cv, o.block, o.counter, o.block_len, o.flags, f); std::memcpy(out, f, 32); }
Output parent_output(const uint32_t l[8], const uint32_t r[8]) {
  Output o; std::memcpy(o.cv, IV, 32); std::memcpy(o.block, l, 32); std::memcpy(o.block + 8, r, 32);
  o.counter = 0; o.block_len = BLOCK_LEN; o.flags = PARENT; return o;
}
// Hash one chunk (<= 1024 bytes) and return its Output (not yet finalised).
Output chunk_output(const uint8_t* in, int64_t len, uint64_t chunk_counter) {
  uint32_t cv[8]; std::memcpy(cv, IV, 32);
  int64_t blocks = len == 0 ? 1 : (len + BLOCK_LEN - 1) / BLOCK_LEN;
  for (int64_t b = 0; b < blocks - 1; b++) {
    uint32_t block[16], out[16];
    load_block(in + b * BLOCK_LEN, BLOCK_LEN, block);
    compress(cv, block, chunk_counter, BLOCK_LEN, b == 0 ? CHUNK_START : 0, out);
    std::memcpy(cv, out, 32);
  }
  Output o; std::memcpy(o.cv, cv, 32);
  uint32_t last_len = (uint32_t)(len - (blocks - 1) * BLOCK_LEN);
  load_block(in + (blocks - 1) * BLOCK_LEN, last_len, o.block);
  o.counter = chunk_counter; o.block_len = last_len;
  o.flags = CHUNK_END | (blocks == 1 ? CHUNK_START : 0);
  return o;
}
}  // namespace

extern "C" void cv_blake3(const uint8_t* input, int64_t len, uint8_t* out32) {
  uint32_t stack[64][8];
  int sp = 0;
  uint64_t chunk = 0;
  int64_t off = 0;
  // Every chunk except the last is complete and gets merged into the CV stack.
  while (len - off > CHUNK_LEN) {
    Output o = chunk_output(input + off, CHUNK_LEN, chunk);
    uint32_t cv[8]; chaining_value(o, cv);
    uint64_t total = ++chunk;
    while ((total & 1) == 0) { Output p = parent_output(stack[--sp], cv); chaining_value(p, cv); total >>= 1; }
    std::memcpy(stack[sp++], cv, 32);
    off += CHUNK_LEN;
  }
  Output o = chunk_output(input + off, len - off, chunk);
  while (sp > 0) { uint32_t cv[8]; chaining_value(o, cv); o = parent_output(stack[--sp], cv); }
  uint32_t f[16];
  compress(o.cv, o.block, 0, o.block_len, o.flags | ROOT, f);
  for (int i = 0; i < 8; i++) { out32[4*i] = f[i]; out32[4*i+1] = f[i] >> 8; out32[4*i+2] = f[i] >> 16; out32[4*i+3] = f[i] >> 24; }
}
