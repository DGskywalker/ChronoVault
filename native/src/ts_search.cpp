#include "chronovault.h"
#if defined(__ARM_NEON)
#include <arm_neon.h>
#endif

// Branch-light binary search down to a 32-element window, then a SIMD count of elements < v.
extern "C" int64_t cv_ts_lower_bound(const int64_t* arr, int64_t n, int64_t v) {
  int64_t lo = 0, len = n;
  while (len > 32) {
    int64_t half = len >> 1;
    lo = (arr[lo + half - 1] < v) ? lo + half : lo;
    len -= half;
  }
  int64_t cnt = 0;
  int64_t i = 0;
#if defined(__ARM_NEON)
  int64x2_t vv = vdupq_n_s64(v);
  uint64x2_t acc = vdupq_n_u64(0);
  for (; i + 2 <= len; i += 2) {
    int64x2_t x = vld1q_s64(arr + lo + i);
    uint64x2_t lt = vcltq_s64(x, vv);       // all-ones where x < v
    acc = vsubq_u64(acc, lt);               // subtracting -1 adds 1
  }
  cnt = (int64_t)(vgetq_lane_u64(acc, 0) + vgetq_lane_u64(acc, 1));
#endif
  for (; i < len; i++) cnt += arr[lo + i] < v;
  return lo + cnt;
}
