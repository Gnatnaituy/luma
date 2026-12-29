mod common;

use std::collections::HashMap;
use std::net::IpAddr;

use common::{load_golden, protocol_v2_fixtures_dir, sorted_json_files};
use luma_sync::crypto::link_salt;
use luma_sync::{
    base64url_decode, base64url_encode, build_aad, canonical_json, chunk_target,
    decode_txt_wire, deduplicate_windows_file_name, destination_file_name, finish_target,
    hex_lower_decode, hex_lower_encode, is_lan_ip, merge, pair_auth_transcript,
    parse_authorization_header, parse_v2_target, sanitize_windows_file_name,
    sanitize_windows_file_name_for_directory, select_candidates, service_instance_name,
    sha256_hex, sort_discovered_endpoints, AeadEnvelope, AnnounceOutcome, ChunkOutcome,
    Direction, Endpoint, FinishOutcome, LinkKeys, MessageKind, PairInvite, PairRequest,
    PairResponse, PairingSession, PairingSecret, ParsedTxt, Platform, ProtocolError,
    ReceivePolicy, Role, Sha256Hasher, SyncEnvelope, TransferAnnounce, TransferAnnounceResponse,
    TransferFinishRequest, TransferFinishResponse, TransferKind, TransferOkResponse,
    TransferReceiveState, TransferRejectReason, TxtRecord, V2Route, ROUTE_PAIR, ROUTE_SYNC,
    ROUTE_TRANSFER_ANNOUNCE, ROUTE_TRANSFER_CHUNK, ROUTE_TRANSFER_FINISH, SERVICE_TYPE,
    SERVICE_TYPE_DNS, SYNC_PROTOCOL_VERSION, TOMBSTONE_RETENTION_SECONDS,
};
use serde_json::Value;

fn bytes_from_hex(value: &Value, key: &str) -> Vec<u8> {
    hex_lower_decode(value[key].as_str().unwrap()).unwrap()
}

fn policy_from_value(value: &Value) -> ReceivePolicy {
    ReceivePolicy {
        receiving_enabled: value["receivingEnabled"].as_bool().unwrap(),
        available_bytes: value["availableBytes"].as_u64(),
        can_create_temporary: value["canCreateTemporary"].as_bool().unwrap(),
    }
}

fn reject_reason_from_str(value: &str) -> TransferRejectReason {
    match value {
        "receiving_disabled" => TransferRejectReason::ReceivingDisabled,
        "size_out_of_range" => TransferRejectReason::SizeOutOfRange,
        "not_enough_space" => TransferRejectReason::NotEnoughSpace,
        "cannot_create_temp" => TransferRejectReason::CannotCreateTemp,
        other => panic!("unknown reject reason: {other}"),
    }
}

fn chunk_outcome_str(outcome: &ChunkOutcome) -> &'static str {
    match outcome {
        ChunkOutcome::Ok => "ok",
        ChunkOutcome::BadChunk => "bad_chunk",
        ChunkOutcome::UnknownSession => "unknown_session",
    }
}

fn endpoint_from_value(value: &Value) -> Endpoint {
    Endpoint::new(
        value["host"].as_str().unwrap(),
        value["port"].as_u64().unwrap() as u16,
    )
    .unwrap()
}

#[test]
fn every_golden_vector_file_is_covered() {
    let dir = protocol_v2_fixtures_dir();
    let files = sorted_json_files(&dir);
    let constants = load_golden("00-constants.json");
    let listed: Vec<String> = constants["goldenFiles"]
        .as_array()
        .unwrap()
        .iter()
        .map(|value| value.as_str().unwrap().to_string())
        .collect();
    assert_eq!(files, listed, "golden vector files and manifest must match");
    assert_eq!(files.len(), 8);
}

#[test]
fn constants_and_error_table_match_golden() {
    use luma_sync::crypto::{
        AEAD_HIGH_TO_LOW_INFO, AEAD_LOW_TO_HIGH_INFO, AUTH_HIGH_TO_LOW_INFO,
        AUTH_LOW_TO_HIGH_INFO, AUTHORIZATION_SCHEME, HKDF_SALT_PREFIX, PAIR_KEY_INFO,
    };
    use luma_sync::pairing::{
        PAIR_FAILURE_WINDOW_SECONDS, PAIR_INVITE_VERSION, PAIR_MANUAL_HEADER, PAIR_MAX_FAILURES_PER_MINUTE,
        PAIR_PROTOCOL_VERSION, PAIR_SESSION_TTL_SECONDS, PAIR_URI_PREFIX,
    };
    use luma_sync::transfer::{
        MAX_ANNOUNCE_NAME_BYTES, MAX_CHUNK_BYTES, MAX_MIME_BYTES, MAX_NAME_CODE_POINTS,
        MAX_TRANSFER_BYTES, STALE_TEMPORARY_RETENTION_SECONDS, TEMPORARY_PREFIX,
        WINDOWS_MAX_PATH_UTF16_UNITS,
    };
    use luma_sync::{
        discovery::{TXT_PROTOCOL_VERSION, TXT_SCHEMA_VERSION},
        aead::{AEAD_NONCE_BYTES, AEAD_TAG_BYTES, AAD_DOMAIN},
        limits::{
            MAX_AUTHORIZATION_HEADER_BYTES, MAX_PAIR_BODY_BYTES, MAX_REQUEST_TARGET_BYTES,
            MAX_SYNC_PLAINTEXT_BYTES, MAX_TRANSFER_CONTROL_PLAINTEXT_BYTES,
        },
    };

    let v = load_golden("00-constants.json");
    assert_eq!(v["protocolVersion"].as_u64().unwrap(), 2);
    assert_eq!(v["pairInviteVersion"].as_u64().unwrap(), 2);
    assert_eq!(v["uriPrefix"], PAIR_URI_PREFIX);
    assert_eq!(v["manualHeader"], PAIR_MANUAL_HEADER);
    assert_eq!(v["serviceType"], SERVICE_TYPE);
    assert_eq!(v["serviceTypeDns"], SERVICE_TYPE_DNS);
    assert_eq!(v["txtSchemaVersion"].as_u64().unwrap(), TXT_SCHEMA_VERSION as u64);
    assert_eq!(v["txtProtocolVersion"].as_u64().unwrap(), TXT_PROTOCOL_VERSION as u64);
    assert_eq!(v["txtKeys"], serde_json::json!(["txtvers", "proto", "id", "role"]));
    assert_eq!(v["txtRoles"], serde_json::json!(["desktop", "mobile"]));
    assert_eq!(v["authorizationScheme"], AUTHORIZATION_SCHEME);
    assert_eq!(v["aad"]["domain"], AAD_DOMAIN);
    assert_eq!(v["aad"]["directions"]["lowToHigh"], Direction::LowToHigh.as_str());
    assert_eq!(v["aad"]["directions"]["highToLow"], Direction::HighToLow.as_str());
    assert_eq!(v["aad"]["messageKinds"]["request"], MessageKind::Request.as_str());
    assert_eq!(v["aad"]["messageKinds"]["response"], MessageKind::Response.as_str());
    assert_eq!(v["hkdf"]["saltPrefix"], HKDF_SALT_PREFIX);
    assert_eq!(v["hkdf"]["pairKeyInfo"], PAIR_KEY_INFO);
    assert_eq!(v["hkdf"]["authLowToHighInfo"], AUTH_LOW_TO_HIGH_INFO);
    assert_eq!(v["hkdf"]["authHighToLowInfo"], AUTH_HIGH_TO_LOW_INFO);
    assert_eq!(v["hkdf"]["aeadLowToHighInfo"], AEAD_LOW_TO_HIGH_INFO);
    assert_eq!(v["hkdf"]["aeadHighToLowInfo"], AEAD_HIGH_TO_LOW_INFO);
    assert_eq!(v["hkdf"]["outputBytes"].as_u64().unwrap(), 32);

    assert_eq!(v["routes"]["pair"], ROUTE_PAIR);
    assert_eq!(v["routes"]["sync"], ROUTE_SYNC);
    assert_eq!(v["routes"]["transferAnnounce"], ROUTE_TRANSFER_ANNOUNCE);
    assert_eq!(v["routes"]["transferChunk"], ROUTE_TRANSFER_CHUNK);
    assert_eq!(v["routes"]["transferFinish"], ROUTE_TRANSFER_FINISH);
    assert_eq!(v["methods"]["all"], "POST");

    assert_eq!(v["pairing"]["protocol"].as_u64().unwrap(), PAIR_PROTOCOL_VERSION as u64);
    assert_eq!(v["pairing"]["inviteSecretBytes"].as_u64().unwrap(), 32);
    assert_eq!(v["pairing"]["nonceBytes"].as_u64().unwrap(), 32);
    assert_eq!(v["pairing"]["sessionTtlSeconds"].as_f64().unwrap(), PAIR_SESSION_TTL_SECONDS);
    assert_eq!(
        v["pairing"]["maxFailedAttempts"].as_u64().unwrap() as usize,
        PAIR_MAX_FAILURES_PER_MINUTE
    );
    assert_eq!(
        v["pairing"]["failureWindowSeconds"].as_f64().unwrap(),
        PAIR_FAILURE_WINDOW_SECONDS
    );
    assert_eq!(v["pairing"]["proofTranscriptHeader"], "luma-v2/pair-proof");
    assert_eq!(v["pairing"]["authTranscriptHeader"], "luma-v2/pair-auth");
    assert_eq!(v["pairInviteVersion"].as_u64().unwrap(), PAIR_INVITE_VERSION as u64);

    assert_eq!(v["aead"]["algorithm"], "AES-256-GCM");
    assert_eq!(v["aead"]["keyBytes"].as_u64().unwrap(), 32);
    assert_eq!(v["aead"]["nonceBytes"].as_u64().unwrap(), AEAD_NONCE_BYTES as u64);
    assert_eq!(v["aead"]["tagBytes"].as_u64().unwrap(), AEAD_TAG_BYTES as u64);

    assert_eq!(v["sync"]["protocol"].as_u64().unwrap(), SYNC_PROTOCOL_VERSION as u64);
    assert_eq!(
        v["sync"]["tombstoneRetentionSeconds"].as_f64().unwrap(),
        TOMBSTONE_RETENTION_SECONDS
    );
    assert_eq!(v["sync"]["canonicalJson"], "LCJ2");
    assert_eq!(
        v["limits"]["maxRequestTargetBytes"].as_u64().unwrap() as usize,
        MAX_REQUEST_TARGET_BYTES
    );
    assert_eq!(
        v["limits"]["maxAuthorizationHeaderBytes"].as_u64().unwrap() as usize,
        MAX_AUTHORIZATION_HEADER_BYTES
    );
    assert_eq!(
        v["limits"]["maxPairBodyBytes"].as_u64().unwrap() as usize,
        MAX_PAIR_BODY_BYTES
    );
    assert_eq!(
        v["limits"]["maxSyncPlaintextBytes"].as_u64().unwrap() as usize,
        MAX_SYNC_PLAINTEXT_BYTES
    );
    assert_eq!(
        v["limits"]["maxTransferControlPlaintextBytes"].as_u64().unwrap() as usize,
        MAX_TRANSFER_CONTROL_PLAINTEXT_BYTES
    );

    assert_eq!(v["transfer"]["maxBytes"].as_u64().unwrap(), MAX_TRANSFER_BYTES);
    assert_eq!(v["transfer"]["maxChunkBytes"].as_u64().unwrap() as usize, MAX_CHUNK_BYTES);
    assert_eq!(
        v["transfer"]["maxNameCodePoints"].as_u64().unwrap() as usize,
        MAX_NAME_CODE_POINTS
    );
    assert_eq!(
        v["transfer"]["maxAnnounceNameBytes"].as_u64().unwrap() as usize,
        MAX_ANNOUNCE_NAME_BYTES
    );
    assert_eq!(v["transfer"]["maxMimeBytes"].as_u64().unwrap() as usize, MAX_MIME_BYTES);
    assert_eq!(v["transfer"]["temporaryPrefix"], TEMPORARY_PREFIX);
    assert_eq!(
        v["transfer"]["staleTemporaryRetentionSeconds"].as_u64().unwrap(),
        STALE_TEMPORARY_RETENTION_SECONDS
    );
    assert_eq!(
        v["transfer"]["windowsMaxPathUtf16Units"].as_u64().unwrap() as usize,
        WINDOWS_MAX_PATH_UTF16_UNITS
    );
    assert_eq!(v["transfer"]["kinds"], serde_json::json!(["file", "text"]));

    let reason_values: Vec<&str> = v["transfer"]["rejectReasons"]
        .as_array()
        .unwrap()
        .iter()
        .map(|value| value.as_str().unwrap())
        .collect();
    let reasons: Vec<&str> = TransferRejectReason::ALL.iter().map(|reason| reason.as_str()).collect();
    assert_eq!(reason_values, reasons);

    let error_values = v["errors"].as_array().unwrap();
    assert_eq!(error_values.len(), ProtocolError::ALL.len());
    for (expected, error) in error_values.iter().zip(ProtocolError::ALL) {
        assert_eq!(expected["code"].as_str().unwrap(), error.wire_code());
        assert_eq!(expected["status"].as_u64().unwrap() as u16, error.http_status());
        assert_eq!(
            error.json_body(),
            format!("{{\"error\":\"{}\"}}", error.wire_code())
        );
    }
}

#[test]
fn pairing_golden_vectors() {
    let v = load_golden("01-pairing.json");
    let secret = PairingSecret::from_base64url(v["secretBase64Url"].as_str().unwrap()).unwrap();
    assert_eq!(hex_lower_encode(secret.as_bytes()), v["secretHex"].as_str().unwrap());

    let inviter_id = v["inviter"]["deviceId"].as_str().unwrap();
    let inviter_name = v["inviter"]["deviceName"].as_str().unwrap();
    let inviter_platform = Platform::parse(v["inviter"]["platform"].as_str().unwrap());
    let joiner_id = v["joiner"]["deviceId"].as_str().unwrap();
    let joiner_name = v["joiner"]["deviceName"].as_str().unwrap();
    let joiner_platform = Platform::parse(v["joiner"]["platform"].as_str().unwrap());

    let invite = PairInvite::new(
        inviter_id,
        v["invite"]["host"].as_str().unwrap(),
        v["invite"]["port"].as_u64().unwrap() as u16,
        secret.clone(),
    )
    .unwrap();
    assert_eq!(invite.to_uri(), v["invite"]["uri"].as_str().unwrap());
    assert_eq!(
        invite.to_manual_text(),
        v["invite"]["manualText"].as_str().unwrap()
    );
    assert_eq!(
        PairInvite::parse_uri(v["invite"]["uri"].as_str().unwrap()).unwrap(),
        invite
    );
    assert_eq!(
        PairInvite::parse_manual_text(v["invite"]["manualText"].as_str().unwrap()).unwrap(),
        invite
    );
    assert_eq!(PairInvite::parse(v["invite"]["uri"].as_str().unwrap()).unwrap(), invite);
    assert_eq!(
        PairInvite::parse(v["invite"]["manualText"].as_str().unwrap()).unwrap(),
        invite
    );

    for rejected in v["rejectedInvites"].as_array().unwrap() {
        let error = PairInvite::parse(rejected["text"].as_str().unwrap()).unwrap_err();
        assert_eq!(
            error.wire_code(),
            rejected["error"].as_str().unwrap(),
            "rejected invite {}",
            rejected["label"]
        );
    }

    let nonce_bytes: [u8; 32] = hex_lower_decode(v["nonceHex"].as_str().unwrap())
        .unwrap()
        .try_into()
        .unwrap();
    let request = PairRequest::create(
        &invite,
        joiner_id,
        joiner_name,
        joiner_platform.clone(),
        nonce_bytes,
    )
    .unwrap();
    assert_eq!(request.protocol, 2);
    assert_eq!(request.to_json_string().unwrap(), v["requestJson"].as_str().unwrap());
    let golden_request: PairRequest = serde_json::from_value(v["request"].clone()).unwrap();
    assert_eq!(request, golden_request);
    // JSON key order / whitespace is not significant on the wire.
    assert_eq!(
        serde_json::to_value(&request).unwrap(),
        v["request"].clone()
    );

    let transcript = request.proof_transcript().unwrap();
    assert_eq!(
        transcript,
        v["proofTranscript"].as_str().unwrap().as_bytes()
    );
    assert_eq!(
        hex_lower_encode(&transcript),
        v["proofTranscriptHex"].as_str().unwrap()
    );
    assert_eq!(request.proof, v["proofBase64Url"].as_str().unwrap());
    assert_eq!(
        hex_lower_encode(&base64url_decode(&request.proof).unwrap()),
        v["proofHex"].as_str().unwrap()
    );
    request.verify_proof(&secret).unwrap();
    golden_request.verify_proof(&secret).unwrap();

    let other_secret = PairingSecret::from_bytes([0x55u8; 32]);
    assert_eq!(
        request.verify_proof(&other_secret),
        Err(ProtocolError::PairingRejected)
    );
    let mut tampered_request = request.clone();
    tampered_request.proof = v["tampered"]["badProof"].as_str().unwrap().to_string();
    assert_eq!(
        tampered_request.verify_proof(&secret),
        Err(ProtocolError::PairingRejected)
    );

    let created_at = v["session"]["createdAt"].as_f64().unwrap();
    let accepted_at = v["session"]["acceptedAt"].as_f64().unwrap();
    let mut session = PairingSession::new(invite.clone(), created_at);
    assert!(!session.is_expired(accepted_at));
    let response = session
        .accept(&request, inviter_name, inviter_platform.clone(), accepted_at)
        .unwrap();
    assert!(session.is_used());
    assert_eq!(
        session
            .accept(&request, inviter_name, inviter_platform.clone(), accepted_at)
            .unwrap_err(),
        ProtocolError::PairingRejected,
        "one-time invite must not be reusable"
    );
    assert_eq!(
        response.to_json_string().unwrap(),
        v["responseJson"].as_str().unwrap()
    );
    let golden_response: PairResponse = serde_json::from_value(v["response"].clone()).unwrap();
    assert_eq!(response, golden_response);
    assert_eq!(
        serde_json::to_value(&response).unwrap(),
        v["response"].clone()
    );

    let auth_transcript = pair_auth_transcript(
        2,
        &request.inviter_device_id,
        &response.inviter_device_name,
        response.inviter_platform.as_str(),
        &request.joiner_device_id,
        &request.nonce,
        &request.proof,
    )
    .unwrap();
    assert_eq!(
        auth_transcript,
        v["authTranscript"].as_str().unwrap().as_bytes()
    );
    assert_eq!(
        hex_lower_encode(&auth_transcript),
        v["authTranscriptHex"].as_str().unwrap()
    );
    assert_eq!(response.auth, v["authBase64Url"].as_str().unwrap());
    assert_eq!(
        hex_lower_encode(&base64url_decode(&response.auth).unwrap()),
        v["authHex"].as_str().unwrap()
    );

    let keys = response.verify_and_derive(&invite, &request).unwrap();
    let direct_keys = LinkKeys::derive(&secret, inviter_id, joiner_id).unwrap();
    let inviter_keys = session.derive_link_keys(&request).unwrap();
    assert_eq!(keys.low_device_id, direct_keys.low_device_id);
    assert_eq!(keys.high_device_id, direct_keys.high_device_id);
    assert_eq!(keys.pair_key, direct_keys.pair_key);
    assert_eq!(keys.auth_low_to_high, direct_keys.auth_low_to_high);
    assert_eq!(keys.auth_high_to_low, direct_keys.auth_high_to_low);
    assert_eq!(keys.aead_low_to_high, direct_keys.aead_low_to_high);
    assert_eq!(keys.aead_high_to_low, direct_keys.aead_high_to_low);
    assert_eq!(inviter_keys.pair_key, keys.pair_key);
    assert_eq!(inviter_keys.auth_low_to_high, keys.auth_low_to_high);
    assert_eq!(inviter_keys.auth_high_to_low, keys.auth_high_to_low);
    assert_eq!(inviter_keys.aead_low_to_high, keys.aead_low_to_high);
    assert_eq!(inviter_keys.aead_high_to_low, keys.aead_high_to_low);

    let mut tampered_response = response.clone();
    tampered_response.auth = v["tampered"]["badAuth"].as_str().unwrap().to_string();
    assert_eq!(
        tampered_response.verify_and_derive(&invite, &request).unwrap_err(),
        ProtocolError::PairingRejected
    );
}

#[test]
fn key_derivation_golden_vectors() {
    let v = load_golden("02-key-derivation.json");
    let secret = PairingSecret::from_base64url(v["secretBase64Url"].as_str().unwrap()).unwrap();
    assert_eq!(hex_lower_encode(secret.as_bytes()), v["secretHex"].as_str().unwrap());

    for case in v["cases"].as_array().unwrap() {
        let label = case["label"].as_str().unwrap();
        let device_a = case["deviceA"].as_str().unwrap();
        let device_b = case["deviceB"].as_str().unwrap();
        assert_eq!(
            link_salt(device_a, device_b).unwrap(),
            case["linkSalt"].as_str().unwrap(),
            "{label} link salt"
        );
        let keys = LinkKeys::derive(&secret, device_a, device_b).unwrap();
        assert_eq!(keys.low_device_id, case["lowDeviceId"].as_str().unwrap(), "{label} low");
        assert_eq!(keys.high_device_id, case["highDeviceId"].as_str().unwrap(), "{label} high");
        let check = |name: &str, bytes: &[u8; 32]| {
            assert_eq!(
                hex_lower_encode(bytes),
                case[format!("{name}Hex")].as_str().unwrap(),
                "{label} {name} hex"
            );
            assert_eq!(
                base64url_encode(bytes),
                case[format!("{name}Base64Url")].as_str().unwrap(),
                "{label} {name} base64url"
            );
        };
        check("pairKey", keys.pair_key.as_bytes());
        check("authLowToHigh", keys.auth_low_to_high.as_bytes());
        check("authHighToLow", keys.auth_high_to_low.as_bytes());
        check("aeadLowToHigh", keys.aead_low_to_high.as_bytes());
        check("aeadHighToLow", keys.aead_high_to_low.as_bytes());

        // 派生与参数顺序无关：交换 deviceA/deviceB 必须得到完全相同的密钥。
        let reversed = LinkKeys::derive(&secret, device_b, device_a).unwrap();
        assert_eq!(reversed.low_device_id, keys.low_device_id);
        assert_eq!(reversed.high_device_id, keys.high_device_id);
        assert_eq!(reversed.pair_key, keys.pair_key);
        assert_eq!(reversed.auth_low_to_high, keys.auth_low_to_high);
        assert_eq!(reversed.auth_high_to_low, keys.auth_high_to_low);
        assert_eq!(reversed.aead_low_to_high, keys.aead_low_to_high);
        assert_eq!(reversed.aead_high_to_low, keys.aead_high_to_low);

        assert_eq!(
            keys.authorization_header(&keys.low_device_id).unwrap(),
            case["authorizationHeaders"]["lowToHigh"].as_str().unwrap()
        );
        assert_eq!(
            keys.authorization_header(&keys.high_device_id).unwrap(),
            case["authorizationHeaders"]["highToLow"].as_str().unwrap()
        );
    }
}

#[test]
fn authorization_golden_vectors() {
    let v = load_golden("04-authorization.json");
    let secret = PairingSecret::from_base64url(v["secretBase64Url"].as_str().unwrap()).unwrap();
    let low = v["lowDeviceId"].as_str().unwrap();
    let high = v["highDeviceId"].as_str().unwrap();
    let keys = LinkKeys::derive(&secret, low, high).unwrap();

    for header_case in v["headers"].as_array().unwrap() {
        let sender = header_case["senderDeviceId"].as_str().unwrap();
        let direction = match header_case["direction"].as_str().unwrap() {
            "low-to-high" => Direction::LowToHigh,
            "high-to-low" => Direction::HighToLow,
            other => panic!("bad direction {other}"),
        };
        let credential = keys.auth_for(direction);
        assert_eq!(
            credential.to_base64url(),
            header_case["credentialBase64Url"].as_str().unwrap()
        );
        assert_eq!(
            keys.authorization_header(sender).unwrap(),
            header_case["header"].as_str().unwrap()
        );
        let header = header_case["header"].as_str().unwrap();
        assert_eq!(keys.verify_authorization_header(sender, header), Ok(()));
        let parsed = parse_authorization_header(header).unwrap();
        assert_eq!(&parsed, credential);
    }

    for variant in v["acceptedVariants"].as_array().unwrap() {
        let sender = variant["senderDeviceId"].as_str().unwrap();
        let header = variant["header"].as_str().unwrap();
        assert_eq!(
            keys.verify_authorization_header(sender, header),
            Ok(()),
            "accepted variant {header:?}"
        );
        let expected = keys.auth_for(keys.direction_for_sender(sender).unwrap());
        assert_eq!(&parse_authorization_header(header).unwrap(), expected);
    }

    for rejected in v["rejectedHeaders"].as_array().unwrap() {
        let header = rejected.as_str().unwrap();
        assert_eq!(
            keys.verify_authorization_header(low, header),
            Err(ProtocolError::Unauthorized),
            "rejected header {header:?}"
        );
    }

    for cross in v["crossDirection"].as_array().unwrap() {
        let sender = cross["senderDeviceId"].as_str().unwrap();
        let header = cross["header"].as_str().unwrap();
        assert_eq!(
            keys.verify_authorization_header(sender, header),
            Err(ProtocolError::Unauthorized),
            "cross-direction header must fail"
        );
    }
}

#[test]
fn aead_golden_vectors() {
    let v = load_golden("03-aead.json");
    let secret = PairingSecret::from_base64url(v["secretBase64Url"].as_str().unwrap()).unwrap();
    let low = v["lowDeviceId"].as_str().unwrap();
    let high = v["highDeviceId"].as_str().unwrap();
    let keys = LinkKeys::derive(&secret, low, high).unwrap();

    for vector in v["vectors"].as_array().unwrap() {
        let name = vector["name"].as_str().unwrap();
        let direction = match vector["direction"].as_str().unwrap() {
            "low-to-high" => Direction::LowToHigh,
            "high-to-low" => Direction::HighToLow,
            other => panic!("{name}: bad direction {other}"),
        };
        let kind = match vector["messageKind"].as_str().unwrap() {
            "request" => MessageKind::Request,
            "response" => MessageKind::Response,
            other => panic!("{name}: bad message kind {other}"),
        };
        let method = vector["method"].as_str().unwrap();
        let target = vector["target"].as_str().unwrap();

        let aad = build_aad(method, target, direction, kind).unwrap();
        assert_eq!(aad, vector["aad"].as_str().unwrap().as_bytes(), "{name}: aad");
        assert_eq!(
            hex_lower_encode(&aad),
            vector["aadHex"].as_str().unwrap(),
            "{name}: aad hex"
        );

        let nonce_bytes = bytes_from_hex(vector, "nonceHex");
        let nonce: [u8; 12] = nonce_bytes.clone().try_into().unwrap();
        assert_eq!(
            base64url_encode(&nonce),
            vector["nonceBase64Url"].as_str().unwrap(),
            "{name}: nonce base64url"
        );

        let plaintext = bytes_from_hex(vector, "plaintextHex");
        if let Some(utf8) = vector.get("plaintextUtf8").and_then(Value::as_str) {
            assert_eq!(plaintext, utf8.as_bytes(), "{name}: plaintextUtf8 vs hex");
        }
        let ciphertext = bytes_from_hex(vector, "ciphertextHex");
        assert_eq!(
            base64url_encode(&ciphertext),
            vector["ciphertextBase64Url"].as_str().unwrap(),
            "{name}: ciphertext base64url"
        );
        let expected_envelope = AeadEnvelope {
            nonce: vector["envelope"]["nonce"].as_str().unwrap().to_string(),
            ciphertext: vector["envelope"]["ciphertext"].as_str().unwrap().to_string(),
        };
        assert_eq!(expected_envelope.nonce, vector["nonceBase64Url"].as_str().unwrap());
        assert_eq!(
            expected_envelope.ciphertext,
            vector["ciphertextBase64Url"].as_str().unwrap()
        );
        assert_eq!(
            expected_envelope.to_json_string().unwrap(),
            vector["envelopeJson"].as_str().unwrap(),
            "{name}: envelope JSON"
        );

        let key = keys.aead_for(direction);
        // 确定性加密（固定 nonce）必须与黄金向量逐字节一致。
        let sealed = AeadEnvelope::encrypt(key, nonce, &aad, &plaintext).unwrap();
        assert_eq!(sealed, expected_envelope, "{name}: seal mismatch");
        // 解密黄金信封。
        let decoded = AeadEnvelope::decode_json(
            vector["envelopeJson"].as_str().unwrap().as_bytes(),
        )
        .unwrap();
        assert_eq!(decoded, expected_envelope);
        assert_eq!(decoded.decrypt(key, &aad).unwrap(), plaintext, "{name}: open mismatch");
        assert_eq!(decoded.nonce_bytes().unwrap(), nonce);
        assert_eq!(decoded.ciphertext_bytes().unwrap(), ciphertext);

        // Authorization 与发送方向一致。
        let sender = vector["senderDeviceId"].as_str().unwrap();
        assert_eq!(keys.direction_for_sender(sender).unwrap(), direction);
        assert_eq!(
            keys.authorization_header(sender).unwrap(),
            vector["authorization"].as_str().unwrap(),
            "{name}: authorization"
        );

        // 负向：反向密钥、AAD 种类变化、密文篡改都必须导致 decrypt_failed。
        let opposite = direction.reverse();
        assert_eq!(
            decoded.decrypt(keys.aead_for(opposite), &aad),
            Err(ProtocolError::DecryptFailed),
            "{name}: opposite direction key must fail"
        );
        let wrong_kind = match kind {
            MessageKind::Request => MessageKind::Response,
            MessageKind::Response => MessageKind::Request,
        };
        let wrong_aad = build_aad(method, target, direction, wrong_kind).unwrap();
        assert_eq!(
            decoded.decrypt(key, &wrong_aad),
            Err(ProtocolError::DecryptFailed),
            "{name}: wrong message kind AAD must fail"
        );
        let mut tampered_ciphertext = ciphertext.clone();
        let last = tampered_ciphertext.len() - 1;
        tampered_ciphertext[last] ^= 0x01;
        let tampered = AeadEnvelope {
            nonce: expected_envelope.nonce.clone(),
            ciphertext: base64url_encode(&tampered_ciphertext),
        };
        assert_eq!(
            tampered.decrypt(key, &aad),
            Err(ProtocolError::DecryptFailed),
            "{name}: tampered ciphertext must fail"
        );

        // 同步明文由本实现重新编码时，必须与黄金明文逐字节一致。
        if target == ROUTE_SYNC {
            if let Some(utf8) = vector.get("plaintextUtf8").and_then(Value::as_str) {
                let envelope = SyncEnvelope::decode_v2_json(utf8.as_bytes()).unwrap();
                assert_eq!(
                    envelope.encode_json().unwrap(),
                    utf8.as_bytes(),
                    "{name}: Rust encode_json must reproduce golden sync plaintext bytes"
                );
            }
        }
    }
}

#[test]
fn sync_envelope_and_merge_golden_vectors() {
    let v = load_golden("05-sync-envelope.json");

    for vector in v["canonicalVectors"].as_array().unwrap() {
        let envelope: SyncEnvelope = serde_json::from_value(vector["envelope"].clone()).unwrap();
        assert_eq!(
            envelope.canonical_json(),
            vector["canonicalJson"].as_str().unwrap(),
            "{}",
            vector["name"]
        );
    }

    for vector in v["canonicalPayloadVectors"].as_array().unwrap() {
        assert_eq!(
            canonical_json(&vector["payload"]),
            vector["canonical"].as_str().unwrap(),
            "{}",
            vector["label"]
        );
    }

    for case in v["mergeCases"].as_array().unwrap() {
        let name = case["name"].as_str().unwrap();
        let local: SyncEnvelope = serde_json::from_value(case["local"].clone()).unwrap();
        let remote: SyncEnvelope = serde_json::from_value(case["remote"].clone()).unwrap();
        let expected: SyncEnvelope = serde_json::from_value(case["merged"].clone()).unwrap();
        let now = case["nowSeconds"].as_f64().unwrap();
        let merged = merge(&local, &remote, now);
        assert_eq!(merged.protocol, 2, "{name}: protocol preserved from local");
        assert_eq!(merged.device_id, local.device_id, "{name}: header from local");
        assert_eq!(
            merged.canonical_json(),
            case["mergedCanonicalJson"].as_str().unwrap(),
            "{name}: merged canonical JSON"
        );
        assert_eq!(
            merged.canonical_json(),
            expected.canonical_json(),
            "{name}: merged object"
        );
        // 幂等。
        assert_eq!(
            merge(&local, &merged, now).canonical_json(),
            merged.canonical_json(),
            "{name}: idempotence"
        );
        // datasets 与输入顺序无关。
        let swapped = merge(&remote, &local, now);
        let mut normalized = merged.clone();
        normalized.datasets = swapped.datasets;
        assert_eq!(
            normalized.canonical_json(),
            merged.canonical_json(),
            "{name}: commutative datasets"
        );
    }

    for protocol in v["unsupportedProtocols"].as_array().unwrap() {
        let mut envelope = SyncEnvelope::new(
            "22222222-2222-4222-8222-222222222222",
            "Windows PC",
            Platform::Windows,
            "2.0.1",
            1.0,
        );
        envelope.protocol = protocol.as_u64().unwrap() as u32;
        assert_eq!(envelope.validate_protocol(), Err(ProtocolError::UnsupportedProtocol));
        let bytes = envelope.encode_json().unwrap();
        assert_eq!(
            SyncEnvelope::decode_v2_json(&bytes).unwrap_err(),
            ProtocolError::UnsupportedProtocol
        );
    }
}

#[test]
fn transfer_golden_vectors() {
    let v = load_golden("06-transfer.json");

    // 消息 DTO 往返。
    let announce: TransferAnnounce =
        serde_json::from_value(v["messages"]["announce"].clone()).unwrap();
    announce.validate().unwrap();
    assert_eq!(
        announce.encode_json().unwrap(),
        v["messages"]["announceJson"].as_str().unwrap().as_bytes()
    );
    let decoded_announce = TransferAnnounce::decode_json(
        v["messages"]["announceJson"].as_str().unwrap().as_bytes(),
    )
    .unwrap();
    assert_eq!(decoded_announce, announce);

    let accepted = TransferAnnounceResponse::accepted();
    assert_eq!(
        accepted.encode_json().unwrap(),
        v["messages"]["acceptedResponseJson"].as_str().unwrap().as_bytes()
    );
    assert_eq!(
        TransferAnnounceResponse::decode_json(
            v["messages"]["acceptedResponseJson"].as_str().unwrap().as_bytes()
        )
        .unwrap(),
        accepted
    );
    let rejected = TransferAnnounceResponse::rejected(TransferRejectReason::ReceivingDisabled);
    assert_eq!(
        rejected.encode_json().unwrap(),
        v["messages"]["rejectedResponseJson"].as_str().unwrap().as_bytes()
    );
    assert_eq!(
        TransferAnnounceResponse::decode_json(
            v["messages"]["rejectedResponseJson"].as_str().unwrap().as_bytes()
        )
        .unwrap(),
        rejected
    );

    let ok_response = TransferOkResponse::ok();
    assert_eq!(
        ok_response.encode_json().unwrap(),
        v["messages"]["chunkOkResponseJson"].as_str().unwrap().as_bytes()
    );
    let finish_request = TransferFinishRequest::default();
    assert_eq!(
        finish_request.encode_json().unwrap(),
        v["messages"]["finishRequestJson"].as_str().unwrap().as_bytes()
    );
    assert_eq!(
        TransferFinishRequest::decode_json(
            v["messages"]["finishRequestJson"].as_str().unwrap().as_bytes()
        )
        .unwrap(),
        finish_request
    );
    let finish_response: TransferFinishResponse =
        serde_json::from_value(v["messages"]["finishResponse"].clone()).unwrap();
    assert_eq!(
        finish_response.encode_json().unwrap(),
        v["messages"]["finishResponseJson"].as_str().unwrap().as_bytes()
    );
    assert_eq!(
        TransferFinishResponse::decode_json(
            v["messages"]["finishResponseJson"].as_str().unwrap().as_bytes()
        )
        .unwrap(),
        finish_response
    );

    // 规范路由目标。
    for route in v["routing"].as_array().unwrap() {
        let sid = route["sid"].as_str().unwrap();
        if let Some(seq) = route.get("seq").and_then(Value::as_u64) {
            let target = chunk_target(sid, seq).unwrap();
            assert_eq!(target, route["chunkTarget"].as_str().unwrap());
            assert_eq!(
                parse_v2_target("POST", &target).unwrap(),
                V2Route::TransferChunk {
                    sid: sid.to_string(),
                    seq
                }
            );
        }
        if let Some(expected_finish) = route.get("finishTarget").and_then(Value::as_str) {
            let finish = finish_target(sid).unwrap();
            assert_eq!(finish, expected_finish);
            assert_eq!(
                parse_v2_target("POST", &finish).unwrap(),
                V2Route::TransferFinish {
                    sid: sid.to_string()
                }
            );
        }
    }

    // SHA-256 与流式哈希。
    for case in v["sha256"].as_array().unwrap() {
        let data = if let Some(text) = case.get("utf8").and_then(Value::as_str) {
            text.as_bytes().to_vec()
        } else {
            hex_lower_decode(case["hex"].as_str().unwrap()).unwrap()
        };
        let expected = case["sha256"].as_str().unwrap();
        assert_eq!(sha256_hex(&data), expected);
        let mut hasher = Sha256Hasher::new();
        let split = data.len() / 2;
        hasher.update(&data[..split]);
        hasher.update(&data[split..]);
        assert_eq!(hasher.finalize_hex(), expected);
    }

    // 状态机场景。
    for scenario in v["scenarios"].as_array().unwrap() {
        let name = scenario["name"].as_str().unwrap();
        let mut state = TransferReceiveState::new();
        let mut metadata_by_id: HashMap<String, TransferAnnounce> = HashMap::new();
        for step in scenario["steps"].as_array().unwrap() {
            match step["op"].as_str().unwrap() {
                "announce" => {
                    let metadata: TransferAnnounce =
                        serde_json::from_value(step["metadata"].clone()).unwrap();
                    let policy = policy_from_value(&step["policy"]);
                    let expected = &step["expect"];
                    let result = state.announce(metadata.clone(), policy);
                    if let Some(error) = expected.get("error").and_then(Value::as_str) {
                        assert_eq!(
                            result.unwrap_err().wire_code(),
                            error,
                            "{name}: announce error"
                        );
                    } else if expected["accepted"].as_bool().unwrap() {
                        assert_eq!(result.unwrap(), AnnounceOutcome::Accepted, "{name}: announce");
                        metadata_by_id.insert(metadata.id.clone(), metadata);
                    } else {
                        let reason =
                            reject_reason_from_str(expected["reason"].as_str().unwrap());
                        assert_eq!(
                            result.unwrap(),
                            AnnounceOutcome::Rejected(reason),
                            "{name}: announce rejection"
                        );
                    }
                }
                "chunk" => {
                    let sid = step["sid"].as_str().unwrap();
                    let seq = step["seq"].as_u64().unwrap();
                    let data = if let Some(text) = step.get("dataUtf8").and_then(Value::as_str) {
                        text.as_bytes().to_vec()
                    } else {
                        hex_lower_decode(step["dataHex"].as_str().unwrap()).unwrap()
                    };
                    let outcome = state.chunk(sid, seq, &data);
                    assert_eq!(
                        chunk_outcome_str(&outcome),
                        step["expect"].as_str().unwrap(),
                        "{name}: chunk"
                    );
                }
                "finish" => {
                    let sid = step["sid"].as_str().unwrap();
                    let outcome = state.finish(sid);
                    let expected = &step["expect"];
                    if let Some(status) = expected.as_str() {
                        assert_eq!(outcome.status_str(), status, "{name}: finish");
                    } else {
                        match outcome {
                            FinishOutcome::Completed { metadata } => {
                                assert_eq!(expected["status"].as_str().unwrap(), "completed");
                                assert_eq!(
                                    destination_file_name(&metadata),
                                    expected["destinationName"].as_str().unwrap(),
                                    "{name}: destination name"
                                );
                                assert!(metadata_by_id.contains_key(&metadata.id));
                            }
                            other => panic!(
                                "{name}: expected completed finish, got {}",
                                other.status_str()
                            ),
                        }
                    }
                }
                other => panic!("{name}: unknown scenario op {other}"),
            }
        }
    }

    // announce 拒绝原因。
    for case in v["announceRejections"].as_array().unwrap() {
        let metadata: TransferAnnounce =
            serde_json::from_value(case["metadata"].clone()).unwrap();
        let policy = policy_from_value(&case["policy"]);
        let expected: TransferAnnounceResponse =
            serde_json::from_value(case["response"].clone()).unwrap();
        let mut state = TransferReceiveState::new();
        let outcome = state.announce(metadata, policy).unwrap();
        assert_eq!(outcome.to_response(), expected, "{}", case["name"]);
        assert_eq!(
            outcome.to_response().encode_json().unwrap(),
            serde_json::to_vec(&expected).unwrap()
        );
        assert!(!outcome.is_accepted());
    }

    // 畸形 announce。
    for case in v["malformedAnnounce"].as_array().unwrap() {
        let metadata: TransferAnnounce =
            serde_json::from_value(case["metadata"].clone()).unwrap();
        let mut state = TransferReceiveState::new();
        let error = state
            .announce(metadata, ReceivePolicy::enabled(None))
            .unwrap_err();
        assert_eq!(
            error.wire_code(),
            case["error"].as_str().unwrap(),
            "{}",
            case["label"]
        );
        assert_eq!(error.http_status(), 400);
    }

    // Windows 文件名净化。
    for case in v["sanitize"].as_array().unwrap() {
        let raw = case["raw"].as_str().unwrap();
        assert_eq!(
            sanitize_windows_file_name(raw),
            case["expected"].as_str().unwrap(),
            "sanitize {raw:?}"
        );
    }

    // 落盘名（file / text）。
    for case in v["destinationName"].as_array().unwrap() {
        let announce = TransferAnnounce {
            id: "44444444-4444-4444-8444-444444444444".to_string(),
            kind: if case["kind"].as_str().unwrap() == "text" {
                TransferKind::Text
            } else {
                TransferKind::File
            },
            name: case["name"].as_str().unwrap().to_string(),
            size: 0,
            mime: String::new(),
            sha256: sha256_hex(b""),
        };
        assert_eq!(
            destination_file_name(&announce),
            case["expected"].as_str().unwrap(),
            "destination {:?}",
            case["name"]
        );
    }

    // 大小写不敏感去重。
    for case in v["deduplicate"].as_array().unwrap() {
        let existing: Vec<String> = case["existing"]
            .as_array()
            .unwrap()
            .iter()
            .map(|value| value.as_str().unwrap().to_string())
            .collect();
        let candidate = case["candidate"].as_str().unwrap();
        assert_eq!(
            deduplicate_windows_file_name(&existing, candidate),
            case["expected"].as_str().unwrap(),
            "deduplicate {candidate:?} against {existing:?}"
        );
    }

    // Windows 路径长度预算。
    for case in v["pathBudget"].as_array().unwrap() {
        let raw = case["raw"].as_str().unwrap();
        let directory = case["directory"].as_str().unwrap();
        let expected = case["expected"].as_str().unwrap();
        assert_eq!(
            sanitize_windows_file_name_for_directory(raw, directory),
            expected
        );
        assert!(luma_sync::windows_path_utf16_units(directory, expected) <= 260);
    }
}

#[test]
fn discovery_golden_vectors() {
    let v = load_golden("07-discovery.json");
    assert_eq!(v["serviceType"], SERVICE_TYPE);
    assert_eq!(v["serviceTypeDns"], SERVICE_TYPE_DNS);

    for doc in v["txt"].as_array().unwrap() {
        let device_id = doc["deviceId"].as_str().unwrap();
        let platform = Platform::parse(doc["platform"].as_str().unwrap());
        let role = Role::parse(doc["role"].as_str().unwrap()).unwrap();
        assert_eq!(Role::for_platform(&platform), role);

        let record = TxtRecord::new(device_id, role).unwrap();
        let record_from_platform = TxtRecord::for_platform(device_id, &platform).unwrap();
        assert_eq!(record, record_from_platform);
        let pairs: Vec<String> = record
            .pairs()
            .into_iter()
            .map(|(key, value)| format!("{key}={value}"))
            .collect();
        let expected_pairs: Vec<String> = doc["pairs"]
            .as_array()
            .unwrap()
            .iter()
            .map(|value| value.as_str().unwrap().to_string())
            .collect();
        assert_eq!(pairs, expected_pairs);
        assert_eq!(
            service_instance_name(device_id).unwrap(),
            doc["instanceName"].as_str().unwrap()
        );
        assert_eq!(
            record.encode_wire_hex().unwrap(),
            doc["wireHex"].as_str().unwrap()
        );
        let wire = hex_lower_decode(doc["wireHex"].as_str().unwrap()).unwrap();
        let parsed = decode_txt_wire(&wire).unwrap();
        assert_eq!(parsed.txtvers, Some(2));
        assert_eq!(parsed.proto, Some(2));
        assert_eq!(parsed.id.as_deref(), Some(device_id));
        assert_eq!(parsed.role.as_deref(), Some(role.as_str()));
        assert!(parsed.matches_peer(device_id));
        assert!(parsed.has_role(role));
        assert_eq!(parsed, TxtRecord::decode_wire(&wire).unwrap());
    }

    for case in v["matchCases"].as_array().unwrap() {
        let pairs: Vec<(String, String)> = case["pairs"]
            .as_array()
            .unwrap()
            .iter()
            .map(|value| {
                let text = value.as_str().unwrap();
                let (key, value) = text.split_once('=').unwrap();
                (key.to_string(), value.to_string())
            })
            .collect();
        let parsed = ParsedTxt::from_pairs(pairs);
        assert_eq!(
            parsed.matches_peer(case["peerDeviceId"].as_str().unwrap()),
            case["matches"].as_bool().unwrap(),
            "{}",
            case["label"]
        );
    }

    for case in v["lanAddresses"].as_array().unwrap() {
        let ip: IpAddr = case["ip"].as_str().unwrap().parse().unwrap();
        assert_eq!(
            is_lan_ip(ip),
            case["allowed"].as_bool().unwrap(),
            "{}",
            case["ip"]
        );
    }

    for case in v["candidateSelection"].as_array().unwrap() {
        let discovered: Vec<Endpoint> = case["discovered"]
            .as_array()
            .unwrap()
            .iter()
            .map(endpoint_from_value)
            .collect();
        let last_known = case
            .get("lastKnown")
            .filter(|value| !value.is_null())
            .map(endpoint_from_value);
        let seed = case
            .get("seed")
            .filter(|value| !value.is_null())
            .map(endpoint_from_value);
        let expected: Vec<Endpoint> = case["expected"]
            .as_array()
            .unwrap()
            .iter()
            .map(endpoint_from_value)
            .collect();
        assert_eq!(
            select_candidates(&discovered, last_known.as_ref(), seed.as_ref()),
            expected,
            "{}",
            case["name"]
        );
    }

    let priority = &v["prioritySort"];
    let mut endpoints: Vec<Endpoint> = priority["endpoints"]
        .as_array()
        .unwrap()
        .iter()
        .map(endpoint_from_value)
        .collect();
    sort_discovered_endpoints(&mut endpoints);
    let expected: Vec<Endpoint> = priority["expectedOrder"]
        .as_array()
        .unwrap()
        .iter()
        .map(endpoint_from_value)
        .collect();
    assert_eq!(endpoints, expected);

    for invalid in v["invalidTxtWire"].as_array().unwrap() {
        let bytes = hex_lower_decode(invalid.as_str().unwrap()).unwrap();
        assert_eq!(
            decode_txt_wire(&bytes).unwrap_err(),
            ProtocolError::BadRequest,
            "invalid TXT wire {invalid}"
        );
    }
}
