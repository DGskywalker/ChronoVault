#include "chronovault.h"
#include <cstring>
#include <utility>

// LSD radix sort, 8 passes of 8 bits. Sign bit flipped so signed order == unsigned order.
// Passes where every key shares the same digit are skipped (common for timestamps).
extern "C" void cv_radix_sort_i64_perm(int64_t* keys, int32_t* perm, int64_t n, int64_t* tmp_keys, int32_t* tmp_perm) {
  if (n <= 1) return;
  auto* src_k = reinterpret_cast<uint64_t*>(keys);
  auto* dst_k = reinterpret_cast<uint64_t*>(tmp_keys);
  int32_t* src_p = perm;
  int32_t* dst_p = tmp_perm;
  const uint64_t flip = 1ULL << 63;
  static thread_local int64_t counts[8][256];
  std::memset(counts, 0, sizeof(counts));
  for (int64_t i = 0; i < n; i++) {
    uint64_t k = src_k[i] ^ flip;
    src_k[i] = k;
    for (int b = 0; b < 8; b++) counts[b][(k >> (b * 8)) & 0xFF]++;
  }
  int swaps = 0;
  for (int b = 0; b < 8; b++) {
    int64_t* c = counts[b];
    bool trivial = false;
    for (int d = 0; d < 256; d++) if (c[d] == n) { trivial = true; break; }
    if (trivial) continue;
    int64_t offs[256];
    int64_t sum = 0;
    for (int d = 0; d < 256; d++) { offs[d] = sum; sum += c[d]; }
    const int shift = b * 8;
    for (int64_t i = 0; i < n; i++) {
      uint64_t k = src_k[i];
      int64_t o = offs[(k >> shift) & 0xFF]++;
      dst_k[o] = k;
      dst_p[o] = src_p[i];
    }
    std::swap(src_k, dst_k);
    std::swap(src_p, dst_p);
    swaps++;
  }
  for (int64_t i = 0; i < n; i++) src_k[i] ^= flip;
  if (swaps & 1) {
    std::memcpy(keys, src_k, sizeof(int64_t) * n);
    std::memcpy(perm, src_p, sizeof(int32_t) * n);
  }
}

extern "C" const char* cv_version() { return "chronovault-native 0.1.0"; }
