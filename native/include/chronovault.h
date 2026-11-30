#pragma once
#include <cstdint>
extern "C" {
// Stable LSD radix sort of signed 64-bit keys, carrying a 32-bit permutation.
// tmp_keys/tmp_perm must each hold n elements. Result is left in keys/perm.
void cv_radix_sort_i64_perm(int64_t* keys, int32_t* perm, int64_t n, int64_t* tmp_keys, int32_t* tmp_perm);
// BLAKE3 (unkeyed, 32-byte output).
void cv_blake3(const uint8_t* input, int64_t len, uint8_t* out32);
// Lower bound: first index i with arr[i] >= v in a sorted array.
int64_t cv_ts_lower_bound(const int64_t* arr, int64_t n, int64_t v);
const char* cv_version();
}
