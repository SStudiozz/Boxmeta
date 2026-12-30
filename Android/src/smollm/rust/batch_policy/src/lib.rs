//! Allocation-free batch policy used by the Android llama.cpp JNI bridge.
//! The inference engine remains llama.cpp; Rust validates the batch cap.

const MIN_BATCH: u32 = 32;
const MAX_BATCH: u32 = 4096;
const DEFAULT_BATCH: u32 = 512;

/// Bound a requested prompt batch by the supported range and model context.
#[no_mangle]
pub extern "C" fn box_effective_batch_size(context_size: u64, requested_max: u32) -> u32 {
    if context_size == 0 {
        return 0;
    }
    let requested = if requested_max == 0 {
        DEFAULT_BATCH
    } else {
        requested_max.clamp(MIN_BATCH, MAX_BATCH)
    };
    requested.min(context_size.min(u32::MAX as u64) as u32).max(1)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn zero_request_uses_default() {
        assert_eq!(box_effective_batch_size(8192, 0), DEFAULT_BATCH);
    }

    #[test]
    fn request_is_clamped() {
        assert_eq!(box_effective_batch_size(8192, 1), MIN_BATCH);
        assert_eq!(box_effective_batch_size(8192, 9000), MAX_BATCH);
    }

    #[test]
    fn context_is_upper_bound() {
        assert_eq!(box_effective_batch_size(128, 512), 128);
    }

    #[test]
    fn zero_context_stays_zero() {
        assert_eq!(box_effective_batch_size(0, 512), 0);
    }
}
