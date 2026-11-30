#include "chronovault.h"
#include <cstdio>
#include <cstring>
#include <vector>
#include <random>
#include <algorithm>
#include <string>

static std::string hex(const uint8_t* b) { char s[65]; for (int i = 0; i < 32; i++) snprintf(s + 2*i, 3, "%02x", b[i]); return s; }

int main() {
  int fails = 0;
  struct V { int n; const char* h; } vecs[] = {
    {0, "af1349b9f5f9a1a6a0404dea36dcc9499bcb25c9adc112b7cc9a93cae41f3262"},
    {1, "2d3adedff11b61f14c886e35afa036736dcd87a74d27b5c1510225d0f592e213"},
    {1023, "10108970eeda3eb932baac1428c7a2163b0e924c9a9e25b35bba72b28f70bd11"},
    {1024, "42214739f095a406f3fc83deb889744ac00df831c10daa55189b5d121c855af7"},
    {1025, "d00278ae47eb27b34faecf67b4fe263f82d5412916c1ffd97c8cb7fb814b8444"},
    {3073, "7124b49501012f81cc7f11ca069ec9226cecb8a2c850cfe644e327d22d3e1cd3"},
    {100000, "d93c23eedaf165a7e0be908ba86f1a7a520d568d2d13cde787c8580c5c72cc54"}};
  for (auto& v : vecs) {
    std::vector<uint8_t> d(v.n); for (int i = 0; i < v.n; i++) d[i] = i % 251;
    uint8_t out[32]; cv_blake3(d.data(), v.n, out);
    if (hex(out) != v.h) { printf("blake3 FAIL n=%d got %s\n", v.n, hex(out).c_str()); fails++; }
  }
  std::mt19937_64 rng(42);
  for (int trial = 0; trial < 20; trial++) {
    int n = 1 + rng() % 100000;
    std::vector<int64_t> k(n), tk(n); std::vector<int32_t> p(n), tp(n);
    for (int i = 0; i < n; i++) { k[i] = (int64_t)(rng() % 1000) - 500 + (trial % 2 ? (int64_t)rng() : 0); p[i] = i; }
    std::vector<std::pair<int64_t,int32_t>> ref(n); for (int i = 0; i < n; i++) ref[i] = {k[i], i};
    std::stable_sort(ref.begin(), ref.end(), [](auto& a, auto& b){ return a.first < b.first; });
    cv_radix_sort_i64_perm(k.data(), p.data(), n, tk.data(), tp.data());
    for (int i = 0; i < n; i++) if (k[i] != ref[i].first || p[i] != ref[i].second) { printf("radix FAIL trial %d\n", trial); fails++; break; }
    int64_t q = (int64_t)(rng() % 1000) - 500;
    int64_t lb = std::lower_bound(k.begin(), k.end(), q) - k.begin();
    if (cv_ts_lower_bound(k.data(), n, q) != lb) { printf("search FAIL\n"); fails++; }
  }
  printf("%s: %d failures\n", cv_version(), fails);
  return fails ? 1 : 0;
}
