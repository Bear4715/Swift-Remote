
// SwiftRemote native protocol core.
//
// This crate deliberately separates wire-format work from socket/TLS transport.
// Android TV Remote v2 uses protobuf messages prefixed by a varint length.

use thiserror::Error;

#[derive(Debug, Error, PartialEq, Eq)]
pub enum FrameError {
    #[error("incomplete varint length")]
    IncompleteLength,
    #[error("varint length overflow")]
    LengthOverflow,
    #[error("incomplete protobuf frame: expected {expected} bytes, got {actual}")]
    IncompleteFrame { expected: usize, actual: usize },
}

#[derive(Debug, Error, PartialEq, Eq)]
pub enum ProtoError {
    #[error("field number must be positive")]
    InvalidFieldNumber,
    #[error("unsupported protobuf wire type {0}")]
    UnsupportedWireType(u8),
    #[error("truncated protobuf field")]
    TruncatedField,
    #[error("varint overflow")]
    VarintOverflow,
}

/// Encode a protobuf message using varint-delimited framing.
pub fn encode_delimited(payload: &[u8]) -> Vec<u8> {
    let mut out = Vec::with_capacity(payload.len() + 5);
    put_varint(payload.len() as u64, &mut out);
    out.extend_from_slice(payload);
    out
}

/// Decode one complete length-delimited protobuf message.
pub fn decode_delimited(input: &[u8]) -> Result<(&[u8], &[u8]), FrameError> {
    let (length, prefix_len) = match read_varint(input) {
        Ok(value) => value,
        Err(ProtoError::TruncatedField) => return Err(FrameError::IncompleteLength),
        Err(ProtoError::VarintOverflow) => return Err(FrameError::LengthOverflow),
        Err(_) => return Err(FrameError::IncompleteLength),
    };

    let size = usize::try_from(length).map_err(|_| FrameError::LengthOverflow)?;
    let available = input.len().saturating_sub(prefix_len);

    if available < size {
        return Err(FrameError::IncompleteFrame {
            expected: size,
            actual: available,
        });
    }

    Ok((
        &input[prefix_len..prefix_len + size],
        &input[prefix_len + size..],
    ))
}

fn put_varint(mut n: u64, out: &mut Vec<u8>) {
    while n >= 0x80 {
        out.push((n as u8) | 0x80);
        n >>= 7;
    }
    out.push(n as u8);
}

fn read_varint(input: &[u8]) -> Result<(u64, usize), ProtoError> {
    let mut value = 0u64;

    for (i, byte) in input.iter().copied().take(10).enumerate() {
        if i == 9 && byte > 1 {
            return Err(ProtoError::VarintOverflow);
        }

        value |= ((byte & 0x7f) as u64) << (i * 7);

        if byte & 0x80 == 0 {
            return Ok((value, i + 1));
        }
    }

    if input.len() < 10 {
        Err(ProtoError::TruncatedField)
    } else {
        Err(ProtoError::VarintOverflow)
    }
}

fn put_tag(field: u32, wire: u8, out: &mut Vec<u8>) -> Result<(), ProtoError> {
    if field == 0 {
        return Err(ProtoError::InvalidFieldNumber);
    }

    put_varint(((field as u64) << 3) | wire as u64, out);
    Ok(())
}

fn put_uint(field: u32, value: u64, out: &mut Vec<u8>) -> Result<(), ProtoError> {
    put_tag(field, 0, out)?;
    put_varint(value, out);
    Ok(())
}

fn put_bytes(field: u32, value: &[u8], out: &mut Vec<u8>) -> Result<(), ProtoError> {
    put_tag(field, 2, out)?;
    put_varint(value.len() as u64, out);
    out.extend_from_slice(value);
    Ok(())
}

/// Encode RemoteMessage.KEY_INJECT (field 10) for Android TV Remote v2.
/// direction: 1 = key down, 2 = key up, 3 = press.
pub fn encode_key_inject(key_code: u32, direction: u32) -> Result<Vec<u8>, ProtoError> {
    if key_code == 0 || !(1..=3).contains(&direction) {
        return Err(ProtoError::InvalidFieldNumber);
    }

    let mut key = Vec::with_capacity(12);
    put_uint(1, key_code as u64, &mut key)?;
    put_uint(2, direction as u64, &mut key)?;

    let mut message = Vec::with_capacity(key.len() + 8);
    put_bytes(10, &key, &mut message)?;

    Ok(encode_delimited(&message))
}

/// Android key codes used by the first remote-control milestone.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
#[repr(i32)]
pub enum TvKey {
    Home = 3,
    Back = 4,
    DpadUp = 19,
    DpadDown = 20,
    DpadLeft = 21,
    DpadRight = 22,
    DpadCenter = 23,
    VolumeUp = 24,
    VolumeDown = 25,
    Power = 26,
    Menu = 82,
    MediaPlayPause = 85,
    MediaStop = 86,
    MediaNext = 87,
    MediaPrevious = 88,
    MediaRewind = 89,
    MediaFastForward = 90,
    Mute = 164,
    Wakeup = 224,
}

#[no_mangle]
pub extern "system" fn Java_com_swiftremote_app_NativeCore_nativeVersion(
    env: jni::JNIEnv,
    _class: jni::objects::JClass,
) -> jni::sys::jstring {
    env.new_string(concat!("SwiftRemote Rust core ", env!("CARGO_PKG_VERSION")))
        .map(|s| s.into_raw())
        .unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
pub extern "system" fn Java_com_swiftremote_app_NativeCore_nativeEncodeKeyInject(
    env: jni::JNIEnv,
    _class: jni::objects::JClass,
    key_code: jni::sys::jint,
    direction: jni::sys::jint,
) -> jni::sys::jbyteArray {
    let encoded = if key_code > 0 && direction > 0 {
        encode_key_inject(key_code as u32, direction as u32).ok()
    } else {
        None
    };

    match encoded {
        Some(bytes) => {
            let array = match env.new_byte_array(bytes.len() as i32) {
                Ok(a) => a,
                Err(_) => return std::ptr::null_mut(),
            };

            let signed: Vec<i8> = bytes.into_iter().map(|b| b as i8).collect();

            if env.set_byte_array_region(&array, 0, &signed).is_err() {
                return std::ptr::null_mut();
            }

            array.into_raw()
        }
        None => std::ptr::null_mut(),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn round_trip_small_payload() {
        let payload = [0x08, 0x96, 0x01];
        let framed = encode_delimited(&payload);
        let (decoded, rest) = decode_delimited(&framed).unwrap();

        assert_eq!(decoded, payload);
        assert!(rest.is_empty());
    }

    #[test]
    fn supports_multi_byte_length() {
        let payload = vec![7u8; 300];
        let framed = encode_delimited(&payload);

        assert_eq!(decode_delimited(&framed).unwrap().0, payload);
    }

    #[test]
    fn detects_truncated_payload() {
        assert!(matches!(
            decode_delimited(&[3, 1, 2]),
            Err(FrameError::IncompleteFrame { .. })
        ));
    }

    #[test]
    fn encodes_dpad_up_key_press() {
        // Outer length=6, field 10 (bytes), inner {key_code=19,direction=3}.
        assert_eq!(
            encode_key_inject(19, 3).unwrap(),
            vec![6, 0x52, 4, 0x08, 19, 0x10, 3]
        );
    }

    #[test]
    fn rejects_invalid_key_or_direction() {
        assert!(encode_key_inject(0, 3).is_err());
        assert!(encode_key_inject(19, 4).is_err());
    }

    #[test]
    fn encodes_key_down_and_key_up() {
        assert_eq!(
            encode_key_inject(19, 1).unwrap(),
            vec![6, 0x52, 4, 0x08, 19, 0x10, 1]
        );

        assert_eq!(
            encode_key_inject(19, 2).unwrap(),
            vec![6, 0x52, 4, 0x08, 19, 0x10, 2]
        );
    }

    #[test]
    fn decoder_preserves_following_frame() {
        let mut both = encode_delimited(&[1, 2]);
        both.extend(encode_delimited(&[3]));

        let (first, rest) = decode_delimited(&both).unwrap();
        let (second, tail) = decode_delimited(rest).unwrap();

        assert_eq!(first, &[1, 2]);
        assert_eq!(second, &[3]);
        assert!(tail.is_empty());
    }
}
