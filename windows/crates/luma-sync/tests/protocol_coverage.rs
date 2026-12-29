mod common;

use std::net::IpAddr;

use luma_sync::crypto::{hkdf_sha256_32, hmac_sha256, hmac_sha256_verify};
use luma_sync::{
    base64url_decode, base64url_encode, build_aad, canonical_json, chunk_target,
    deduplicate_windows_file_name, destination_file_name, finish_target, hex_lower_decode,
    hex_lower_encode, is_reserved_windows_name, is_stale_temporary, merge, merge_dataset,
    parse_authorization_header, parse_v2_target, prune_expired_tombstones,
    sanitize_windows_file_name, sanitize_windows_file_name_for_directory, select_candidates,
    sha256_hex, sort_discovered_endpoints, windows_path_utf16_units, AeadEnvelope, AeadKey,
    AnnounceOutcome, ChunkOutcome, Direction, Endpoint, FinishOutcome, LinkKeys, MessageKind,
    PairInvite, PairRequest, PairResponse, PairingSecret, PairingSession, Platform, ProtocolError,
    ReceivePolicy, Role, SyncDataset, SyncEnvelope, SyncRecord, TransferAnnounce, TransferKind,
    TransferReceiveState, TransferRejectReason, TxtRecord, V2Route, MAX_TRANSFER_BYTES,
    TOMBSTONE_RETENTION_SECONDS, winner,
};
use serde_json::{json, Value};

const MAC: &str = "11111111-1111-4111-8111-111111111111";
const WIN: &str = "22222222-2222-4222-8222-222222222222";
const HIGH_B: &str = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb";
const SID: &str = "44444444-4444-4444-8444-444444444444";

fn test_secret() -> PairingSecret {
    PairingSecret::from_bytes([7u8; 32])
}

fn live(id: &str, device: &str, updated_at: f64, payload: Value) -> SyncRecord {
    SyncRecord {
        id: id.to_string(),
        device_id: device.to_string(),
        updated_at,
        deleted_at: None,
        payload,
    }
}

fn tombstone(id: &str, device: &str, updated_at: f64) -> SyncRecord {
    SyncRecord {
        id: id.to_string(),
        device_id: device.to_string(),
        updated_at,
        deleted_at: Some(updated_at),
        payload: json!({}),
    }
}

fn empty_envelope(device: &str) -> SyncEnvelope {
    SyncEnvelope::new(device, "Device", Platform::Windows, "2.0.1", 1000.0)
}

fn valid_announce(id: &str, name: &str, data: &[u8]) -> TransferAnnounce {
    TransferAnnounce {
        id: id.to_string(),
        kind: TransferKind::File,
        name: name.to_string(),
        size: data.len() as u64,
        mime: "application/octet-stream".to_string(),
        sha256: sha256_hex(data),
    }
}

#[test]
fn primitive_known_answer_tests() {
    assert_eq!(
        sha256_hex(b""),
        "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"
    );
    assert_eq!(
        sha256_hex(b"abc"),
        "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
    );

    // RFC 4231 test case 2.
    let hmac_expected = "5bdcc146bf60754e6a042426089575c75a003f089d2739839dec58b964ec3843";
    let tag = hmac_sha256(b"Jefe", b"what do ya want for nothing?").unwrap();
    assert_eq!(hex_lower_encode(&tag), hmac_expected);
    assert!(hmac_sha256_verify(
        b"Jefe",
        b"what do ya want for nothing?",
        &hex_lower_decode(hmac_expected).unwrap()
    ));
    assert!(!hmac_sha256_verify(
        b"Jefe",
        b"what do ya want for nothing?",
        &[0u8; 32]
    ));

    // RFC 5869 test case 1, first 32 bytes of OKM.
    let ikm = [0x0bu8; 22];
    let salt = hex_lower_decode("000102030405060708090a0b0c").unwrap();
    let info = hex_lower_decode("f0f1f2f3f4f5f6f7f8f9").unwrap();
    let okm = hkdf_sha256_32(&ikm, &salt, &info).unwrap();
    assert_eq!(
        hex_lower_encode(&okm),
        "3cb25f25faacd57a90434f64d0362f2a2d2d0a90cf1a5a4c5db02d56ecc4c5bf"
    );

    // AES-256-GCM known-answer: zero key/nonce, empty plaintext/AAD -> tag only.
    let zero_key = AeadKey::from_bytes([0u8; 32]);
    let envelope = AeadEnvelope::encrypt(&zero_key, [0u8; 12], b"", b"").unwrap();
    assert_eq!(
        hex_lower_encode(&envelope.ciphertext_bytes().unwrap()),
        "530f8afbc74536b9a963b4f1c4cb738b"
    );
    assert_eq!(envelope.decrypt(&zero_key, b"").unwrap(), b"");

    // Same zero key/nonce/AAD, plaintext "hello".
    let envelope = AeadEnvelope::encrypt(&zero_key, [0u8; 12], b"", b"hello").unwrap();
    assert_eq!(
        hex_lower_encode(&envelope.ciphertext_bytes().unwrap()),
        "a6c22c51228b908f7f62ffcea6a92fabef39bf4d93"
    );
    assert_eq!(envelope.decrypt(&zero_key, b"").unwrap(), b"hello");
}

#[test]
fn random_nonce_envelopes_are_unique_and_roundtrip() {
    let keys = LinkKeys::derive(&test_secret(), MAC, WIN).unwrap();
    let key = keys.aead_for(Direction::LowToHigh);
    let aad = build_aad("POST", "/v2/sync", Direction::LowToHigh, MessageKind::Request).unwrap();
    let first = AeadEnvelope::encrypt_random(key, &aad, b"first").unwrap();
    let second = AeadEnvelope::encrypt_random(key, &aad, b"second").unwrap();
    assert_ne!(first.nonce, second.nonce);
    assert_eq!(first.nonce_bytes().unwrap().len(), 12);
    assert_eq!(first.decrypt(key, &aad).unwrap(), b"first");
    assert_eq!(second.decrypt(key, &aad).unwrap(), b"second");
}

#[test]
fn envelope_shape_errors_are_bad_envelope_and_decrypt_errors_are_decrypt_failed() {
    let keys = LinkKeys::derive(&test_secret(), MAC, WIN).unwrap();
    let key = keys.aead_for(Direction::LowToHigh);
    let aad = build_aad("POST", "/v2/sync", Direction::LowToHigh, MessageKind::Request).unwrap();

    for bad in [
        b"not json".as_slice(),
        b"{}".as_slice(),
        br#"{"nonce":"AAAA","ciphertext":"AAAAAAAAAAAAAAAAAAAAAA"}"#.as_slice(),
        br#"{"nonce":"AAAAAAAAAAAAAAAA","ciphertext":"AAAA"}"#.as_slice(),
        br#"{"nonce":"AAAAAAAAAAAAAAAA","ciphertext":"not+base64url!!"}"#.as_slice(),
        br#"{"nonce":"AAAAAAAAAAAAAAAA=","ciphertext":"AAAAAAAAAAAAAAAAAAAAAA"}"#.as_slice(),
    ] {
        assert_eq!(
            AeadEnvelope::decode_json(bad).unwrap_err(),
            ProtocolError::BadEnvelope,
            "input {:?}",
            String::from_utf8_lossy(bad)
        );
    }

    let envelope = AeadEnvelope::encrypt_random(key, &aad, b"payload").unwrap();
    let other_key = keys.aead_for(Direction::HighToLow);
    assert_eq!(envelope.decrypt(other_key, &aad), Err(ProtocolError::DecryptFailed));
    assert_eq!(
        envelope.decrypt(key, b"wrong aad"),
        Err(ProtocolError::DecryptFailed)
    );
    let mut raw = envelope.ciphertext_bytes().unwrap();
    raw[0] ^= 0x80;
    let mutated = AeadEnvelope {
        nonce: envelope.nonce.clone(),
        ciphertext: base64url_encode(&raw),
    };
    assert_eq!(mutated.decrypt(key, &aad), Err(ProtocolError::DecryptFailed));
}

#[test]
fn aad_construction_binds_domain_method_target_direction_and_kind() {
    let target = "/v2/transfer/chunk?sid=44444444-4444-4444-8444-444444444444&seq=3";
    let aad = build_aad("POST", target, Direction::LowToHigh, MessageKind::Request).unwrap();
    assert_eq!(
        String::from_utf8(aad.clone()).unwrap(),
        format!("luma-v2\nPOST\n{target}\nlow-to-high\nrequest")
    );
    let response = build_aad("POST", target, Direction::HighToLow, MessageKind::Response).unwrap();
    assert_eq!(
        String::from_utf8(response).unwrap(),
        format!("luma-v2\nPOST\n{target}\nhigh-to-low\nresponse")
    );
    assert_ne!(aad, build_aad("POST", "/v2/sync", Direction::LowToHigh, MessageKind::Request).unwrap());
    assert_ne!(aad, build_aad("POST", target, Direction::LowToHigh, MessageKind::Response).unwrap());
    assert_ne!(aad, build_aad("POST", target, Direction::HighToLow, MessageKind::Request).unwrap());

    for (method, target) in [
        ("GET", "/v2/sync"),
        ("POST", ""),
        ("POST", "v2/sync"),
        ("POST", "/v2/sync?x=1#frag"),
        ("POST", "/v2/sync\r\n"),
        ("POST", "/v2/sync "),
    ] {
        assert_eq!(
            build_aad(method, target, Direction::LowToHigh, MessageKind::Request).unwrap_err(),
            ProtocolError::BadRequest,
            "{method} {target:?}"
        );
    }
    let long_target = format!("/v2/{}", "a".repeat(2048));
    assert_eq!(
        build_aad("POST", &long_target, Direction::LowToHigh, MessageKind::Request).unwrap_err(),
        ProtocolError::BadRequest
    );
}

#[test]
fn route_parsing_and_canonical_targets() {
    assert_eq!(parse_v2_target("POST", "/v2/pair").unwrap(), V2Route::Pair);
    assert_eq!(parse_v2_target("POST", "/v2/sync").unwrap(), V2Route::Sync);
    assert_eq!(
        parse_v2_target("POST", "/v2/transfer/announce").unwrap(),
        V2Route::TransferAnnounce
    );
    let chunk = chunk_target(SID, u64::MAX).unwrap();
    assert_eq!(
        chunk,
        format!("/v2/transfer/chunk?sid={SID}&seq=18446744073709551615")
    );
    assert_eq!(
        parse_v2_target("POST", &chunk).unwrap(),
        V2Route::TransferChunk {
            sid: SID.to_string(),
            seq: u64::MAX
        }
    );
    let finish = finish_target(SID).unwrap();
    assert_eq!(
        parse_v2_target("POST", &finish).unwrap(),
        V2Route::TransferFinish {
            sid: SID.to_string()
        }
    );
    assert_eq!(V2Route::Sync.method(), "POST");
    assert_eq!(V2Route::Sync.path(), "/v2/sync");
    assert_eq!(V2Route::Sync.target(), "/v2/sync");
    assert!(V2Route::Sync.requires_aead());
    assert!(V2Route::Sync.requires_authorization());
    assert!(!V2Route::Pair.requires_aead());
    assert_eq!(
        V2Route::TransferChunk {
            sid: SID.to_string(),
            seq: 7
        }
        .target(),
        format!("/v2/transfer/chunk?sid={SID}&seq=7")
    );
    assert_eq!(chunk_target(SID, 0).unwrap(), format!("/v2/transfer/chunk?sid={SID}&seq=0"));

    let cases: Vec<(String, String, ProtocolError)> = vec![
        ("GET".into(), "/v2/sync".into(), ProtocolError::MethodNotAllowed),
        ("PUT".into(), "/v2/pair".into(), ProtocolError::MethodNotAllowed),
        (
            "GET".into(),
            "/v2/transfer/announce".into(),
            ProtocolError::MethodNotAllowed,
        ),
        ("POST".into(), "/v2/unknown".into(), ProtocolError::NotFound),
        ("GET".into(), "/v2/unknown".into(), ProtocolError::NotFound),
        ("POST".into(), "/v1/sync".into(), ProtocolError::NotFound),
        ("POST".into(), "/v2/sync?x=1".into(), ProtocolError::BadRequest),
        ("POST".into(), "/v2/pair?x=1".into(), ProtocolError::BadRequest),
        (
            "POST".into(),
            "/v2/transfer/announce?x=1".into(),
            ProtocolError::BadRequest,
        ),
        ("POST".into(), "/v2/transfer/chunk".into(), ProtocolError::BadRequest),
        (
            "POST".into(),
            format!("/v2/transfer/chunk?seq=0&sid={SID}"),
            ProtocolError::BadRequest,
        ),
        (
            "POST".into(),
            format!("/v2/transfer/chunk?sid={}&seq=0", HIGH_B.to_uppercase()),
            ProtocolError::BadRequest,
        ),
        (
            "POST".into(),
            format!("/v2/transfer/chunk?sid={SID}&seq=01"),
            ProtocolError::BadRequest,
        ),
        (
            "POST".into(),
            format!("/v2/transfer/chunk?sid={SID}&seq=-1"),
            ProtocolError::BadRequest,
        ),
        (
            "POST".into(),
            format!("/v2/transfer/chunk?sid={SID}&seq=0&extra=1"),
            ProtocolError::BadRequest,
        ),
        (
            "POST".into(),
            format!("/v2/transfer/chunk?sid={SID}&seq=18446744073709551616"),
            ProtocolError::BadRequest,
        ),
        (
            "POST".into(),
            "/v2/transfer/finish".into(),
            ProtocolError::BadRequest,
        ),
        (
            "POST".into(),
            format!("/v2/transfer/finish?sid={}&x=1", HIGH_B.to_uppercase()),
            ProtocolError::BadRequest,
        ),
        ("POST".into(), format!("/v2/sync?sid={SID}"), ProtocolError::BadRequest),
        ("POST".into(), "not-a-target".into(), ProtocolError::BadRequest),
        ("POST".into(), "/v2/sync#x".into(), ProtocolError::BadRequest),
        ("POST".into(), "/v2/sync ".into(), ProtocolError::BadRequest),
        (
            "POST".into(),
            format!("/v2/{}", "a".repeat(2048)),
            ProtocolError::BadRequest,
        ),
    ];
    for (method, target, expected) in cases {
        assert_eq!(
            parse_v2_target(&method, &target).unwrap_err(),
            expected,
            "{method} {target:?}"
        );
    }
    assert_eq!(chunk_target("not-a-uuid", 0).unwrap_err(), ProtocolError::BadRequest);
    assert_eq!(chunk_target(&HIGH_B.to_uppercase(), 0).unwrap_err(), ProtocolError::BadRequest);
    assert_eq!(finish_target("not-a-uuid").unwrap_err(), ProtocolError::BadRequest);
}

#[test]
fn pairing_session_expiry_rate_limit_and_validation() {
    let secret = test_secret();
    let invite = PairInvite::new(MAC, "192.168.1.5", 47821, secret.clone()).unwrap();
    let nonce = [0x20u8; 32];
    let request = PairRequest::create(&invite, WIN, "Windows PC", Platform::Windows, nonce).unwrap();
    let mut bad_proof = request.clone();
    let mut proof_bytes = base64url_decode(&bad_proof.proof).unwrap();
    proof_bytes[0] ^= 0xff;
    bad_proof.proof = base64url_encode(&proof_bytes);

    // Expiry boundary: created_at + 600 is expired (now >= expires_at).
    let mut session = PairingSession::new(invite.clone(), 1000.0);
    assert_eq!(session.expires_at(), 1600.0);
    assert!(!session.is_expired(1599.999));
    assert!(session.is_expired(1600.0));
    assert_eq!(
        session.accept(&bad_proof, "Mac", Platform::MacOs, 1600.0).unwrap_err(),
        ProtocolError::PairingRejected
    );
    let mut fresh = PairingSession::new(invite.clone(), 1000.0);
    assert!(fresh.accept(&request, "Mac", Platform::MacOs, 1599.999).is_ok());

    // Five failures within 60s lock the session even for a valid proof.
    let mut session = PairingSession::new(invite.clone(), 1000.0);
    for index in 0..5 {
        let now = 1001.5 + index as f64;
        assert_eq!(
            session.accept(&bad_proof, "Mac", Platform::MacOs, now).unwrap_err(),
            ProtocolError::PairingRejected
        );
    }
    assert_eq!(session.failure_count(1005.5), 5);
    assert!(!session.is_used());
    assert_eq!(
        session.accept(&request, "Mac", Platform::MacOs, 1007.0).unwrap_err(),
        ProtocolError::PairingRejected,
        "rate limited session must reject even a valid proof"
    );
    // At 1062.0 only the failure at 1001.5 has left the 60s window.
    assert_eq!(session.failure_count(1062.0), 4);
    assert!(session.accept(&request, "Mac", Platform::MacOs, 1062.0).is_ok());

    // Malformed request fields are 400 and do not count as proof failures.
    let mut session = PairingSession::new(invite.clone(), 1000.0);
    let mut malformed = request.clone();
    malformed.joiner_device_name = "bad\nname".to_string();
    assert_eq!(
        session.accept(&malformed, "Mac", Platform::MacOs, 1001.0).unwrap_err(),
        ProtocolError::BadRequest
    );
    assert_eq!(session.failure_count(1001.0), 0);
    assert!(!session.is_used());

    let mut wrong_protocol = request.clone();
    wrong_protocol.protocol = 3;
    assert_eq!(
        session.accept(&wrong_protocol, "Mac", Platform::MacOs, 1001.0).unwrap_err(),
        ProtocolError::UnsupportedProtocol
    );
    assert_eq!(
        wrong_protocol.verify_proof(&secret).unwrap_err(),
        ProtocolError::UnsupportedProtocol
    );

    let mut wrong_inviter = request.clone();
    wrong_inviter.inviter_device_id = HIGH_B.to_string();
    assert_eq!(
        session.accept(&wrong_inviter, "Mac", Platform::MacOs, 1001.0).unwrap_err(),
        ProtocolError::PairingRejected
    );
    assert_eq!(session.failure_count(1001.0), 1);

    // Inviter name validation failure is a server-side 400 and must not consume session.
    let mut clean = PairingSession::new(invite.clone(), 1000.0);
    assert_eq!(
        clean.accept(&request, "bad\nname", Platform::MacOs, 1001.0).unwrap_err(),
        ProtocolError::BadRequest
    );
    assert!(!clean.is_used());

    // Response field mismatches are rejected.
    let mut session = PairingSession::new(invite.clone(), 1000.0);
    let response = session.accept(&request, "Mac", Platform::MacOs, 1001.0).unwrap();
    for mutate in [
        |r: &mut PairResponse| r.nonce = base64url_encode(&[0x44u8; 32]),
        |r: &mut PairResponse| r.joiner_device_id = HIGH_B.to_string(),
        |r: &mut PairResponse| r.inviter_device_id = HIGH_B.to_string(),
        |r: &mut PairResponse| r.protocol = 3,
        |r: &mut PairResponse| r.inviter_device_name = String::new(),
    ] {
        let mut bad = response.clone();
        mutate(&mut bad);
        assert_eq!(
            bad.verify_and_derive(&invite, &request).unwrap_err(),
            ProtocolError::PairingRejected
        );
    }
}

#[test]
fn invite_uri_and_manual_text_edge_cases() {
    let secret = test_secret();
    let invite = PairInvite::new(MAC, "fd00::1", 47821, secret.clone()).unwrap();
    assert_eq!(invite.host(), "fd00::1");
    assert!(invite.to_uri().contains("host=fd00%3A%3A1"));
    assert!(invite.to_manual_text().contains("host=fd00::1"));
    assert_eq!(PairInvite::parse(&invite.to_uri()).unwrap(), invite);
    assert_eq!(PairInvite::parse(&invite.to_manual_text()).unwrap(), invite);

    let invite = PairInvite::new(MAC, "FD00:0:0::1", 47821, secret.clone()).unwrap();
    assert_eq!(invite.host(), "fd00::1");
    let invite = PairInvite::new(MAC, "MacBook.Local", 47821, secret.clone()).unwrap();
    assert_eq!(invite.host(), "macbook.local");

    // Reordered URI params and CRLF/blank-line manual text are accepted.
    let reordered =
        format!("luma://pair?key={}&port=47821&host=192.168.1.5&inviter={MAC}&v=2", secret.to_base64url());
    assert_eq!(PairInvite::parse_uri(&reordered).unwrap().inviter_device_id(), MAC);
    let crlf = format!(
        "\r\nluma-pair-v2\r\n\r\nkey={}\r\nport=47821\r\nhost=192.168.1.5\r\ninviter={MAC}\r\n\r\n",
        secret.to_base64url()
    );
    assert_eq!(PairInvite::parse(&crlf).unwrap().port(), 47821);

    // Duplicate URI params are rejected.
    let duplicate = format!(
        "luma://pair?v=2&v=2&inviter={MAC}&host=192.168.1.5&port=47821&key={}",
        secret.to_base64url()
    );
    assert_eq!(PairInvite::parse_uri(&duplicate).unwrap_err(), ProtocolError::BadRequest);

    for bad_host in [
        "",
        "bad host",
        "[fd00::1]",
        "a..b",
        "-bad.local",
        "foo/bar",
        "localhost",
        "mac.localhost",
        "192.168.1.5:47821",
        "192.168.001.1",
        "127.1",
    ] {
        assert_eq!(
            PairInvite::new(MAC, bad_host, 47821, secret.clone()).unwrap_err(),
            ProtocolError::BadRequest,
            "host {bad_host:?}"
        );
    }
    assert_eq!(
        PairInvite::new(MAC, "192.168.1.5", 0, secret.clone()).unwrap_err(),
        ProtocolError::BadRequest
    );
    assert_eq!(
        PairInvite::new("not-a-uuid", "192.168.1.5", 47821, secret.clone()).unwrap_err(),
        ProtocolError::BadRequest
    );

    let generated = PairInvite::generate(MAC, "192.168.1.5", 47821).unwrap();
    assert_eq!(generated.secret().as_bytes().len(), 32);
    assert_eq!(PairInvite::parse(&generated.to_manual_text()).unwrap(), generated);

    // 随机 nonce 路径：每次生成不同 nonce，且生成的请求 proof 可验证。
    let first = PairRequest::create_with_random_nonce(
        &invite,
        WIN,
        "Windows PC",
        Platform::Windows,
    )
    .unwrap();
    let second = PairRequest::create_with_random_nonce(
        &invite,
        WIN,
        "Windows PC",
        Platform::Windows,
    )
    .unwrap();
    assert_ne!(first.nonce, second.nonce);
    assert_eq!(base64url_decode(&first.nonce).unwrap().len(), 32);
    first.verify_proof(invite.secret()).unwrap();
}

#[test]
fn secret_debug_is_redacted_and_key_derivation_validates_inputs() {
    let secret = test_secret();
    let debug_secret = format!("{secret:?}");
    assert!(debug_secret.contains("redacted"));
    assert!(!debug_secret.contains(&secret.to_hex()));

    let keys = LinkKeys::derive(&secret, MAC, WIN).unwrap();
    let debug_keys = format!("{keys:?}");
    assert!(debug_keys.contains("redacted"));
    assert!(!debug_keys.contains(&keys.pair_key.to_hex()));
    assert!(!debug_keys.contains(&keys.aead_low_to_high.to_hex()));

    assert_eq!(LinkKeys::derive(&secret, MAC, MAC).unwrap_err(), ProtocolError::BadRequest);
    assert_eq!(
        LinkKeys::derive(&secret, &HIGH_B.to_uppercase(), WIN).unwrap_err(),
        ProtocolError::BadRequest
    );
    assert_eq!(LinkKeys::derive(&secret, "mac", WIN).unwrap_err(), ProtocolError::BadRequest);
    assert_eq!(
        keys.other_device_id("00000000-0000-4000-8000-000000000000").unwrap_err(),
        ProtocolError::BadRequest
    );
    assert_eq!(
        keys.direction_for_sender("00000000-0000-4000-8000-000000000000").unwrap_err(),
        ProtocolError::Unauthorized
    );
    assert_eq!(
        keys.verify_authorization_header(
            "00000000-0000-4000-8000-000000000000",
            &keys.authorization_header(MAC).unwrap()
        ),
        Err(ProtocolError::Unauthorized)
    );
    assert_eq!(
        parse_authorization_header("Luma2 AAAA").unwrap_err(),
        ProtocolError::Unauthorized
    );
    assert_eq!(
        PairingSecret::from_base64url("AAAA").unwrap_err(),
        ProtocolError::BadRequest
    );
    assert_eq!(
        PairingSecret::from_base64url(&format!("{}=", base64url_encode(&[1u8; 32]))).unwrap_err(),
        ProtocolError::BadRequest
    );
    assert_eq!(
        PairRequest::from_json_str("{").unwrap_err(),
        ProtocolError::BadRequest
    );
}

#[test]
fn merge_retention_passthrough_order_and_id_sorting() {
    let now = 10_000_000.0;
    let cutoff = now - TOMBSTONE_RETENTION_SECONDS;

    // Pass-through dataset: content/order preserved, only expired tombstones dropped.
    let mut local = empty_envelope(WIN);
    local.transfer_port = Some(47821);
    let mut remote = empty_envelope(MAC);
    remote.datasets.insert(
        "weather.locations".to_string(),
        SyncDataset {
            records: vec![
                live("z", MAC, 5.0, json!({"name": "z"})),
                tombstone("fresh", MAC, cutoff),
                tombstone("expired", MAC, cutoff - 0.001),
                live("a", MAC, 1.0, json!({"name": "a"})),
            ],
        },
    );
    remote.datasets.insert(
        "future.onlyRemote".to_string(),
        SyncDataset {
            records: vec![live("x", MAC, 2.0, json!({"custom": true}))],
        },
    );
    let merged = merge(&local, &remote, now);
    assert_eq!(merged.transfer_port, Some(47821));
    assert_eq!(
        merged.datasets["weather.locations"]
            .records
            .iter()
            .map(|record| record.id.as_str())
            .collect::<Vec<_>>(),
        vec!["z", "fresh", "a"],
        "pass-through preserves order while pruning expired tombstones"
    );
    assert_eq!(merged.datasets["future.onlyRemote"].records.len(), 1);
    assert_eq!(merged.datasets["future.onlyRemote"].records[0].payload, json!({"custom": true}));

    // Only-local pass-through also pruned.
    let mut only_local = empty_envelope(WIN);
    only_local.datasets.insert(
        "calendar.events".to_string(),
        SyncDataset {
            records: vec![tombstone("old", WIN, cutoff - 1.0), live("live", WIN, 1.0, json!({"k": 1}))],
        },
    );
    let merged = merge(&only_local, &empty_envelope(MAC), now);
    assert_eq!(
        merged.datasets["calendar.events"]
            .records
            .iter()
            .map(|record| record.id.as_str())
            .collect::<Vec<_>>(),
        vec!["live"]
    );

    // Strict boundary: updatedAt == cutoff is kept; anything smaller is dropped.
    let mut both_local = empty_envelope(WIN);
    let mut both_remote = empty_envelope(MAC);
    both_local.datasets.insert(
        "calendar.events".to_string(),
        SyncDataset {
            records: vec![
                tombstone("t-below", WIN, cutoff - 0.001),
                tombstone("t-at", WIN, cutoff),
                tombstone("t-above", WIN, cutoff + 0.001),
                live("live-old", WIN, 0.001, json!({"k": 1})),
            ],
        },
    );
    both_remote.datasets.insert("calendar.events".to_string(), SyncDataset { records: vec![] });
    let merged = merge(&both_local, &both_remote, now);
    assert_eq!(
        merged.datasets["calendar.events"]
            .records
            .iter()
            .map(|record| record.id.as_str())
            .collect::<Vec<_>>(),
        vec!["live-old", "t-above", "t-at"]
    );

    // Records merged from both sides sort by id code point order.
    let mut local = empty_envelope(WIN);
    local.datasets.insert(
        "calendar.events".to_string(),
        SyncDataset {
            records: vec![
                live("e2", WIN, 2.0, json!({})),
                live("e10", WIN, 3.0, json!({})),
            ],
        },
    );
    let mut remote = empty_envelope(MAC);
    remote.datasets.insert(
        "calendar.events".to_string(),
        SyncDataset {
            records: vec![
                live("e9", MAC, 4.0, json!({})),
                live("e1", MAC, 5.0, json!({})),
            ],
        },
    );
    let merged = merge(&local, &remote, now);
    assert_eq!(
        merged.datasets["calendar.events"]
            .records
            .iter()
            .map(|record| record.id.as_str())
            .collect::<Vec<_>>(),
        vec!["e1", "e10", "e2", "e9"]
    );
}

#[test]
fn winner_tie_breaks_by_updated_at_device_id_and_canonical_payload() {
    // 1. updatedAt.
    let older = live("x", "a", 10.0, json!({"v": "old"}));
    let newer = live("x", "b", 11.0, json!({"v": "new"}));
    assert_eq!(winner(&older, &newer).payload, json!({"v": "new"}));
    assert_eq!(winner(&newer, &older).payload, json!({"v": "new"}));

    // 2. deviceId (higher code point wins), payload irrelevant.
    let low_device = live("x", "a-device", 5.0, json!({"v": 999}));
    let high_device = live("x", "b-device", 5.0, json!({"v": 1}));
    assert_eq!(winner(&low_device, &high_device).device_id, "b-device");
    assert_eq!(winner(&high_device, &low_device).device_id, "b-device");

    // 3. canonical payload string comparison.
    // Keys are sorted before comparison: {"b":1,"a":1} -> {"a":1,"b":1} < {"a":2}.
    let left = live("x", "same", 5.0, json!({"b": 1, "a": 1}));
    let right = live("x", "same", 5.0, json!({"a": 2}));
    assert_eq!(
        winner(&left, &right).canonical_payload_text(),
        r#"{"a":2}"#
    );
    assert_eq!(
        winner(&right, &left).canonical_payload_text(),
        r#"{"a":2}"#
    );

    // Numbers compare as canonical strings: "10" < "9", so payload with 9 wins.
    let ten = live("x", "same", 5.0, json!({"n": 10}));
    let nine = live("x", "same", 5.0, json!({"n": 9}));
    assert_eq!(winner(&ten, &nine).payload, json!({"n": 9}));
    assert_eq!(winner(&nine, &ten).payload, json!({"n": 9}));

    // Tombstone payload is treated as {}; "{}" > "{"k":1}" because '}' > '"'.
    let tomb = tombstone("x", "same", 5.0);
    let tomb_with_payload = SyncRecord {
        payload: json!({"ignored": true}),
        ..tomb.clone()
    };
    let alive = live("x", "same", 5.0, json!({"k": 1}));
    assert_eq!(tomb.canonical_payload_text(), "{}");
    assert_eq!(tomb_with_payload.canonical_payload_text(), "{}");
    assert!(winner(&alive, &tomb).is_tombstone());
    assert!(winner(&tomb, &alive).is_tombstone());
    assert!(winner(&alive, &tomb_with_payload).is_tombstone());
    assert_eq!(
        winner(&alive, &tomb_with_payload).canonical_json(),
        r#"{"deletedAt":5,"deviceId":"same","id":"x","payload":{},"updatedAt":5}"#
    );

    // Equal canonical payload keeps local (documented tie).
    let one = live("x", "same", 5.0, json!({"a": 1}));
    let one_reordered = live("x", "same", 5.0, json!({"a": 1.0}));
    assert_eq!(winner(&one, &one_reordered).payload, json!({"a": 1}));
    assert_eq!(winner(&one_reordered, &one).payload, json!({"a": 1.0}));

    // merge_dataset merges two records with the same id and keeps distinct ids.
    let dataset_a = SyncDataset { records: vec![left.clone(), SyncRecord { id: "y".into(), ..nine.clone() }] };
    let dataset_b = SyncDataset { records: vec![right.clone(), SyncRecord { id: "y".into(), ..ten.clone() }] };
    let merged_dataset = merge_dataset(&dataset_a, &dataset_b);
    assert_eq!(merged_dataset.records.len(), 2);
    assert_eq!(merged_dataset.records[0].id, "x");
    assert_eq!(merged_dataset.records[0].payload, json!({"a": 2}));
    assert_eq!(merged_dataset.records[1].id, "y");
    assert_eq!(merged_dataset.records[1].payload, json!({"n": 9}));
    assert_eq!(prune_expired_tombstones(&dataset_a, 5.0 + TOMBSTONE_RETENTION_SECONDS).records.len(), 2);
}


#[test]
fn sync_envelope_decode_and_validation() {
    let mut envelope = SyncEnvelope::new(WIN, "Windows PC", Platform::Windows, "2.0.1", 1234.5);
    envelope.transfer_port = Some(47821);
    envelope.datasets.insert(
        "calendar.events".to_string(),
        SyncDataset {
            records: vec![SyncRecord {
                id: "e1".to_string(),
                device_id: WIN.to_string(),
                updated_at: 100.0,
                deleted_at: None,
                payload: json!({"title": "x", "unknownField": {"nested": [1, 2.5]}}),
            }],
        },
    );
    let encoded = envelope.encode_json().unwrap();
    assert_eq!(SyncEnvelope::decode_v2_json(&encoded).unwrap(), envelope);
    assert_eq!(
        SyncEnvelope::decode_v2_json_for_peer(&encoded, WIN).unwrap(),
        envelope
    );
    assert_eq!(
        SyncEnvelope::decode_v2_json_for_peer(&encoded, MAC).unwrap_err(),
        ProtocolError::BadRequest
    );
    assert_eq!(
        SyncEnvelope::decode_v2_json(b"not json").unwrap_err(),
        ProtocolError::BadRequest
    );

    // Unknown top-level fields are ignored; unknown platform is preserved;
    // missing datasets/deletedAt/payload use defaults.
    let raw = json!({
        "protocol": 2,
        "deviceId": WIN,
        "deviceName": "Windows PC",
        "platform": "ios",
        "appVersion": "9",
        "syncedAt": 1.0,
        "futureTopLevel": {"ignored": true},
        "datasets": {
            "future.dataset": {"records": [{"id": "x", "deviceId": WIN, "updatedAt": 2.0, "extraRecordField": 1}]}
        }
    });
    let parsed = SyncEnvelope::decode_v2_json(raw.to_string().as_bytes()).unwrap();
    assert_eq!(parsed.platform, Platform::Other("ios".to_string()));
    assert_eq!(parsed.platform.as_str(), "ios");
    assert_eq!(parsed.transfer_port, None);
    let record = &parsed.datasets["future.dataset"].records[0];
    assert_eq!(record.deleted_at, None);
    assert_eq!(record.payload, json!({}));
    assert_eq!(record.updated_at, 2.0);
    assert_eq!(parsed.encode_json().unwrap(), {
        let mut normalized = parsed.clone();
        normalized.platform = Platform::Other("ios".to_string());
        serde_json::to_vec(&normalized).unwrap()
    });
    let minimal = json!({
        "protocol": 2, "deviceId": WIN, "deviceName": "W",
        "platform": "windows", "appVersion": "1", "syncedAt": 3.0
    });
    let parsed = SyncEnvelope::decode_v2_json(minimal.to_string().as_bytes()).unwrap();
    assert!(parsed.datasets.is_empty());

    // transferPort must be an integer in 1..=65535 when present.
    for bad_port in [json!(0), json!(65536), json!(-1), json!(1.5), json!("47821")] {
        let mut raw = minimal.clone();
        raw["transferPort"] = bad_port.clone();
        assert_eq!(
            SyncEnvelope::decode_v2_json(raw.to_string().as_bytes()).unwrap_err(),
            ProtocolError::BadRequest,
            "transferPort {bad_port}"
        );
    }
    let mut with_port = minimal.clone();
    with_port["transferPort"] = json!(47821);
    assert_eq!(
        SyncEnvelope::decode_v2_json(with_port.to_string().as_bytes())
            .unwrap()
            .transfer_port,
        Some(47821)
    );

    // Protocol mismatches.
    for protocol in [0u32, 1, 3, 99] {
        let mut bad = envelope.clone();
        bad.protocol = protocol;
        assert_eq!(bad.validate_protocol(), Err(ProtocolError::UnsupportedProtocol));
        assert_eq!(
            SyncEnvelope::decode_v2_json(&bad.encode_json().unwrap()).unwrap_err(),
            ProtocolError::UnsupportedProtocol
        );
    }

    // Tombstone payload is normalized in canonical form even if input is non-empty.
    let mut env = empty_envelope(WIN);
    env.datasets.insert(
        "calendar.events".to_string(),
        SyncDataset {
            records: vec![SyncRecord {
                id: "e1".to_string(),
                device_id: WIN.to_string(),
                updated_at: 1.0,
                deleted_at: Some(1.0),
                payload: json!({"ignored": true}),
            }],
        },
    );
    assert_eq!(
        env.canonical_json(),
        r#"{"appVersion":"2.0.1","datasets":{"calendar.events":{"records":[{"deletedAt":1,"deviceId":"22222222-2222-4222-8222-222222222222","id":"e1","payload":{},"updatedAt":1}]}},"deviceId":"22222222-2222-4222-8222-222222222222","deviceName":"Device","platform":"windows","protocol":2,"syncedAt":1000}"#
    );
    // Unknown top-level fields are not re-serialized; canonical ignores struct field order.
    assert_eq!(canonical_json(&json!({"b": 1, "a": [2, 3]})), r#"{"a":[2,3],"b":1}"#);
}

#[test]
fn transfer_chunk_state_machine_edges() {
    // 1 MiB chunk is accepted; 1 MiB + 1 is rejected and aborts the session.
    let data = vec![0u8; 1024 * 1024];
    let announce = valid_announce(SID, "big.bin", &data);
    let mut state = TransferReceiveState::new();
    assert_eq!(
        state.announce(announce.clone(), ReceivePolicy::enabled(None)).unwrap(),
        AnnounceOutcome::Accepted
    );
    assert_eq!(state.chunk(SID, 0, &[0u8; 1024 * 1024 + 1]), ChunkOutcome::BadChunk);
    assert_eq!(state.active_session_count(), 0);
    assert_eq!(state.finish(SID), FinishOutcome::UnknownSession);

    assert_eq!(
        state.announce(announce.clone(), ReceivePolicy::enabled(None)).unwrap(),
        AnnounceOutcome::Accepted
    );
    assert_eq!(state.chunk(SID, 0, &data), ChunkOutcome::Ok);
    assert_eq!(state.session_progress(SID), Some((1024 * 1024, 1)));
    assert_eq!(state.finish(SID).status_str(), "completed");

    // Empty chunk aborts even when the file is already fully written.
    let mut state = TransferReceiveState::new();
    let small = valid_announce(SID, "small.bin", b"hello");
    state.announce(small.clone(), ReceivePolicy::enabled(None)).unwrap();
    assert_eq!(state.chunk(SID, 0, b"hello"), ChunkOutcome::Ok);
    assert_eq!(state.chunk(SID, 1, b""), ChunkOutcome::BadChunk);
    assert_eq!(state.active_session_count(), 0);

    // Non-empty extra chunk after full is ignored regardless of seq.
    state.announce(small.clone(), ReceivePolicy::enabled(None)).unwrap();
    assert_eq!(state.chunk(SID, 0, b"hello"), ChunkOutcome::Ok);
    assert_eq!(state.chunk(SID, 42, b"extra"), ChunkOutcome::Ok);
    assert_eq!(state.finish(SID).status_str(), "completed");

    // Chunk exceeding declared size aborts.
    let mut state = TransferReceiveState::new();
    state.announce(small.clone(), ReceivePolicy::enabled(None)).unwrap();
    assert_eq!(state.chunk(SID, 0, b"hello!"), ChunkOutcome::BadChunk);
    assert_eq!(state.finish(SID), FinishOutcome::UnknownSession);

    // Out-of-order seq aborts.
    let mut state = TransferReceiveState::new();
    state.announce(small.clone(), ReceivePolicy::enabled(None)).unwrap();
    assert_eq!(state.chunk(SID, 1, b"hello"), ChunkOutcome::BadChunk);
    assert_eq!(state.active_session_count(), 0);

    // Unknown session and abandon.
    let mut state = TransferReceiveState::new();
    assert_eq!(state.chunk("missing", 0, b"x"), ChunkOutcome::UnknownSession);
    assert_eq!(state.finish("missing"), FinishOutcome::UnknownSession);
    assert!(!state.abandon("missing"));
    state.announce(small.clone(), ReceivePolicy::enabled(None)).unwrap();
    assert!(state.abandon(SID));
    assert_eq!(state.active_session_count(), 0);

    // Idempotent announce keeps progress; re-announce after finish starts fresh.
    let mut state = TransferReceiveState::new();
    state.announce(small.clone(), ReceivePolicy::enabled(None)).unwrap();
    assert_eq!(state.chunk(SID, 0, b"he"), ChunkOutcome::Ok);
    assert_eq!(state.session_progress(SID), Some((2, 1)));
    assert_eq!(
        state.announce(small.clone(), ReceivePolicy::enabled(None)).unwrap(),
        AnnounceOutcome::Accepted
    );
    assert_eq!(state.session_progress(SID), Some((2, 1)));
    assert_eq!(state.chunk(SID, 1, b"llo"), ChunkOutcome::Ok);
    assert_eq!(state.finish(SID).status_str(), "completed");
    assert_eq!(
        state.announce(small.clone(), ReceivePolicy::enabled(None)).unwrap(),
        AnnounceOutcome::Accepted
    );
    assert_eq!(state.session_progress(SID), Some((0, 0)));

    // Finish before full / mismatch.
    let mut state = TransferReceiveState::new();
    state.announce(small.clone(), ReceivePolicy::enabled(None)).unwrap();
    assert_eq!(state.finish(SID), FinishOutcome::ChecksumMismatch);
    assert_eq!(state.active_session_count(), 0);

    // Zero-size file needs no chunks and ignores extras.
    let empty = valid_announce(SID, "empty.bin", b"");
    let mut state = TransferReceiveState::new();
    assert_eq!(state.announce(empty.clone(), ReceivePolicy::enabled(None)).unwrap(), AnnounceOutcome::Accepted);
    assert_eq!(state.finish(SID).status_str(), "completed");
    state.announce(empty, ReceivePolicy::enabled(None)).unwrap();
    assert_eq!(state.chunk(SID, 0, b"x"), ChunkOutcome::Ok);
    assert_eq!(state.finish(SID).status_str(), "completed");
}

#[test]
fn transfer_limits_policy_and_malformed_announce() {
    // Exact 4 GiB is accepted by announce; 4 GiB + 1 is rejected with size_out_of_range.
    let max_announce = TransferAnnounce {
        id: SID.to_string(),
        kind: TransferKind::File,
        name: "max.bin".to_string(),
        size: MAX_TRANSFER_BYTES,
        mime: String::new(),
        sha256: sha256_hex(b""),
    };
    let mut state = TransferReceiveState::new();
    assert_eq!(
        state.announce(max_announce.clone(), ReceivePolicy::enabled(Some(MAX_TRANSFER_BYTES))).unwrap(),
        AnnounceOutcome::Accepted
    );
    assert!(state.abandon(SID));
    assert_eq!(
        state
            .announce(max_announce.clone(), ReceivePolicy::enabled(Some(MAX_TRANSFER_BYTES - 1)))
            .unwrap(),
        AnnounceOutcome::Rejected(TransferRejectReason::NotEnoughSpace)
    );
    let mut too_big = max_announce.clone();
    too_big.size = MAX_TRANSFER_BYTES + 1;
    assert_eq!(
        state.announce(too_big, ReceivePolicy::enabled(None)).unwrap(),
        AnnounceOutcome::Rejected(TransferRejectReason::SizeOutOfRange)
    );

    let small = valid_announce(SID, "small.bin", b"hello");
    assert_eq!(
        TransferReceiveState::new()
            .announce(small.clone(), ReceivePolicy::default())
            .unwrap(),
        AnnounceOutcome::Rejected(TransferRejectReason::ReceivingDisabled)
    );
    assert_eq!(
        TransferReceiveState::new()
            .announce(
                small.clone(),
                ReceivePolicy {
                    receiving_enabled: true,
                    available_bytes: Some(4),
                    can_create_temporary: true
                }
            )
            .unwrap(),
        AnnounceOutcome::Rejected(TransferRejectReason::NotEnoughSpace)
    );
    assert_eq!(
        TransferReceiveState::new()
            .announce(
                small.clone(),
                ReceivePolicy {
                    receiving_enabled: true,
                    available_bytes: None,
                    can_create_temporary: false
                }
            )
            .unwrap(),
        AnnounceOutcome::Rejected(TransferRejectReason::CannotCreateTemp)
    );
    // Rejected announce creates no session and does not block a later accepted one.
    let mut state = TransferReceiveState::new();
    assert_eq!(
        state.announce(small.clone(), ReceivePolicy::default()).unwrap(),
        AnnounceOutcome::Rejected(TransferRejectReason::ReceivingDisabled)
    );
    assert_eq!(state.active_session_count(), 0);
    assert_eq!(
        state.announce(small.clone(), ReceivePolicy::enabled(None)).unwrap(),
        AnnounceOutcome::Accepted
    );

    // Malformed announce JSON / fields.
    for bad in [
        b"not json".as_slice(),
        br#"{"id":"44444444-4444-4444-8444-444444444444"}"#.as_slice(),
        br#"{"id":"44444444-4444-4444-8444-444444444444","kind":"file","name":"x","size":1.5,"mime":"","sha256":"e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"}"#.as_slice(),
        br#"{"id":"44444444-4444-4444-8444-444444444444","kind":"file","name":"x","size":-1,"mime":"","sha256":"e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"}"#.as_slice(),
        br#"{"id":"44444444-4444-4444-8444-444444444444","kind":"folder","name":"x","size":1,"mime":"","sha256":"e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"}"#.as_slice(),
    ] {
        assert_eq!(
            TransferAnnounce::decode_json(bad).unwrap_err(),
            ProtocolError::MalformedAnnounce
        );
    }
    // Unknown announce JSON fields are ignored (forward compatible).
    let mut value = serde_json::to_value(&small).unwrap();
    value["futureField"] = json!(true);
    assert_eq!(
        TransferAnnounce::decode_json(value.to_string().as_bytes()).unwrap(),
        small
    );
    // Oversized raw name / mime lengths.
    let mut long_name = small.clone();
    long_name.name = "n".repeat(1025);
    assert_eq!(
        TransferReceiveState::new()
            .announce(long_name, ReceivePolicy::enabled(None))
            .unwrap_err(),
        ProtocolError::MalformedAnnounce
    );
    let mut long_mime = small;
    long_mime.mime = "m".repeat(256);
    assert_eq!(
        TransferReceiveState::new()
            .announce(long_mime, ReceivePolicy::enabled(None))
            .unwrap_err(),
        ProtocolError::MalformedAnnounce
    );
    assert!(!is_stale_temporary(24 * 3600));
    assert!(is_stale_temporary(24 * 3600 + 1));
}

#[test]
fn windows_name_sanitization_and_deduplication_edges() {
    assert_eq!(sanitize_windows_file_name(&"a".repeat(181)), "a".repeat(180));
    assert_eq!(
        sanitize_windows_file_name(&"😀".repeat(200)),
        "😀".repeat(180),
        "limit counts Unicode code points, not UTF-16 units or bytes"
    );
    let long_reserved = format!("CON.{}", "a".repeat(200));
    let sanitized = sanitize_windows_file_name(&long_reserved);
    assert!(sanitized.starts_with("_CON."));
    assert!(sanitized.chars().count() <= 180);
    assert!(!sanitized.ends_with('.') && !sanitized.ends_with(' '));
    assert_eq!(sanitize_windows_file_name("   "), "unnamed");
    assert_eq!(sanitize_windows_file_name("..."), "unnamed");
    assert_eq!(sanitize_windows_file_name("COM¹"), "_COM¹");
    assert_eq!(sanitize_windows_file_name("lpt³.jpg"), "_lpt³.jpg");
    assert_eq!(sanitize_windows_file_name("conin$"), "_conin$");
    assert_eq!(sanitize_windows_file_name("CONOUT$.txt"), "_CONOUT$.txt");
    assert_eq!(sanitize_windows_file_name("a:b/c\\d"), "a-b-c-d");
    assert_eq!(sanitize_windows_file_name("report.pdf "), "report.pdf");
    assert_eq!(sanitize_windows_file_name("x."), "x");
    assert_eq!(
        sanitize_windows_file_name("\u{0007}\u{0085}abc\u{2028}def"),
        "abcdef"
    );
    assert_eq!(
        sanitize_windows_file_name("中文 文件名（最终）.pdf"),
        "中文 文件名（最终）.pdf"
    );
    assert_eq!(sanitize_windows_file_name(". . ."), "unnamed");
    assert_eq!(sanitize_windows_file_name("...hidden..."), "...hidden");

    for reserved in [
        "CON",
        "con.txt",
        "Aux .log",
        "PRN",
        "NUL",
        "COM1",
        "COM9.txt",
        "COM¹",
        "LPT1",
        "LPT³",
        "CONIN$",
        "CONOUT$",
    ] {
        assert!(is_reserved_windows_name(reserved), "{reserved} should be reserved");
    }
    for not_reserved in ["COM0", "COM10", "LPT0", "CONX", "CONSOLE", "_CON", "NULL", "AUXILIARY"] {
        assert!(
            !is_reserved_windows_name(not_reserved),
            "{not_reserved} should not be reserved"
        );
    }

    // Text destination: append .txt without exceeding 180 code points.
    let long_text = TransferAnnounce {
        id: SID.to_string(),
        kind: TransferKind::Text,
        name: "a".repeat(180),
        size: 0,
        mime: String::new(),
        sha256: sha256_hex(b""),
    };
    let destination = destination_file_name(&long_text);
    assert_eq!(destination, format!("{}.txt", "a".repeat(176)));
    assert_eq!(destination.chars().count(), 180);
    let text_with_ext = TransferAnnounce {
        name: "note.MD".to_string(),
        ..long_text.clone()
    };
    assert_eq!(destination_file_name(&text_with_ext), "note.MD");
    let file_named_text = TransferAnnounce {
        kind: TransferKind::File,
        name: "note".to_string(),
        ..long_text
    };
    assert_eq!(destination_file_name(&file_named_text), "note");

    // Dedup keeps total length within 180 code points.
    let long_candidate = "a".repeat(180);
    let deduped = deduplicate_windows_file_name(&[long_candidate.clone()], &long_candidate);
    assert_eq!(deduped, format!("{} (2)", "a".repeat(176)));
    assert_eq!(deduped.chars().count(), 180);
    let long_ext_candidate = format!("{}.txt", "b".repeat(170));
    let deduped = deduplicate_windows_file_name(&[long_ext_candidate.clone()], &long_ext_candidate);
    assert!(deduped.chars().count() <= 180);
    assert!(deduped.ends_with(" (2).txt"));
    assert_ne!(deduped.to_lowercase(), long_ext_candidate.to_lowercase());

    // Many collisions terminate and pick the next free suffix.
    let existing: Vec<String> = (1..=11)
        .map(|index| {
            if index == 1 {
                "a.txt".to_string()
            } else {
                format!("a ({index}).txt")
            }
        })
        .collect();
    assert_eq!(deduplicate_windows_file_name(&existing, "a.txt"), "a (12).txt");

    // Path budget helpers.
    let directory = "C:\\Users\\luma\\Downloads\\Luma";
    assert_eq!(windows_path_utf16_units(directory, "report.txt"), 40);
    assert_eq!(
        windows_path_utf16_units("C:\\Users\\luma\\Downloads\\Luma\\", "report.txt"),
        40
    );
    let long_directory = format!("C:\\{}", "d".repeat(100));
    let raw = format!("{}.txt", "x".repeat(170));
    let fitted = sanitize_windows_file_name_for_directory(&raw, &long_directory);
    assert_eq!(fitted, format!("{}.txt", "x".repeat(151)));
    assert!(windows_path_utf16_units(&long_directory, &fitted) <= 260);
    let emoji_raw = format!("{}.txt", "😀".repeat(100));
    let fitted = sanitize_windows_file_name_for_directory(&emoji_raw, &long_directory);
    assert_eq!(fitted, format!("{}.txt", "😀".repeat(75)));
    assert_eq!(fitted.encode_utf16().count(), 154);
    assert!(windows_path_utf16_units(&long_directory, &fitted) <= 260);
}

#[test]
fn discovery_helpers_edges() {
    assert_eq!(TxtRecord::new("not-a-uuid", Role::Desktop).unwrap_err(), ProtocolError::BadRequest);
    assert_eq!(
        luma_sync::service_instance_name("not-a-uuid").unwrap_err(),
        ProtocolError::BadRequest
    );
    assert_eq!(Role::parse("spaceship"), None);
    assert_eq!(Role::parse(" MOBILE "), Some(Role::Mobile));
    let parsed = luma_sync::ParsedTxt::from_pairs([
        ("proto", "2"),
        ("id", WIN),
        ("role", "SPACESHIP"),
        ("futureKey", "v"),
        ("futureKey", "v2"),
        ("ignoredEntry", "x"),
    ]);
    assert_eq!(parsed.proto, Some(2));
    assert_eq!(parsed.id.as_deref(), Some(WIN));
    assert_eq!(parsed.role.as_deref(), Some("spaceship"));
    assert_eq!(parsed.unknown.get("futureKey").map(String::as_str), Some("v2"));
    assert!(parsed.matches_peer(WIN));
    assert!(!parsed.matches_peer(MAC));

    assert_eq!(
        luma_sync::decode_txt_wire(&[]).unwrap(),
        luma_sync::ParsedTxt::default()
    );
    // Entry without '=' and zero-length entry are ignored.
    let wire = b"\x00\x05hello";
    assert_eq!(luma_sync::decode_txt_wire(wire).unwrap(), luma_sync::ParsedTxt::default());

    assert_eq!(Endpoint::new("192.168.1.5", 0).unwrap_err(), ProtocolError::BadRequest);
    assert_eq!(Endpoint::new("bad host", 1).unwrap_err(), ProtocolError::BadRequest);
    assert_eq!(Endpoint::new("192.168.001.1", 47821).unwrap_err(), ProtocolError::BadRequest);
    assert_eq!(Endpoint::new("127.1", 47821).unwrap_err(), ProtocolError::BadRequest);
    let mapped = Endpoint::new("::ffff:192.168.1.7", 47821).unwrap();
    assert_eq!(mapped.host(), "192.168.1.7");
    assert_eq!(mapped.display(), "192.168.1.7:47821");
    let v6 = Endpoint::new("FD00:0:0::1", 47821).unwrap();
    assert_eq!(v6.host(), "fd00::1");
    assert_eq!(v6.display(), "[fd00::1]:47821");
    let hostname = Endpoint::new("MacBook.LOCAL.", 47821).unwrap();
    assert_eq!(hostname.host(), "macbook.local");
    let localhost = Endpoint::new("localhost", 47821).unwrap();
    assert!(!luma_sync::is_lan_endpoint(&localhost));
    assert!(luma_sync::is_lan_endpoint(&hostname));
    assert!(!luma_sync::is_lan_endpoint(&Endpoint::new("127.0.0.1", 47821).unwrap()));
    assert!(!luma_sync::is_lan_endpoint(&Endpoint::new("8.8.8.8", 47821).unwrap()));

    // Candidate chain never exceeds 4 and caps discovery at 2.
    let discovered: Vec<Endpoint> = [
        ("192.168.1.1", 1),
        ("192.168.1.2", 2),
        ("192.168.1.3", 3),
    ]
    .into_iter()
    .map(|(host, port)| Endpoint::new(host, port).unwrap())
    .collect();
    let last = Endpoint::new("192.168.1.4", 4).unwrap();
    let seed = Endpoint::new("192.168.1.5", 5).unwrap();
    let selected = select_candidates(&discovered, Some(&last), Some(&seed));
    assert_eq!(selected.len(), 4);
    assert_eq!(selected[0], discovered[0]);
    assert_eq!(selected[1], discovered[1]);
    assert_eq!(selected[2], last);
    assert_eq!(selected[3], seed);
    // Dedupe across sources.
    assert_eq!(
        select_candidates(&[discovered[0].clone()], Some(&discovered[0]), Some(&seed)),
        vec![discovered[0].clone(), seed]
    );

    // Priority ordering: IPv4 private (stable), IPv6 ULA, IPv4 link-local, IPv6 link-local, hostname.
    let mut endpoints: Vec<Endpoint> = [
        ("fe80::1", 1),
        ("169.254.1.2", 2),
        ("fd00::1", 3),
        ("192.168.1.5", 4),
        ("10.0.0.2", 5),
        ("macbook.local", 6),
    ]
    .into_iter()
    .map(|(host, port)| Endpoint::new(host, port).unwrap())
    .collect();
    sort_discovered_endpoints(&mut endpoints);
    let hosts: Vec<&str> = endpoints.iter().map(|endpoint| endpoint.host()).collect();
    assert_eq!(
        hosts,
        vec!["192.168.1.5", "10.0.0.2", "fd00::1", "169.254.1.2", "fe80::1", "macbook.local"]
    );

    // LAN address boundaries.
    for (ip, allowed) in [
        ("10.0.0.1", true),
        ("172.16.0.1", true),
        ("172.31.255.255", true),
        ("172.32.0.1", false),
        ("192.168.0.1", true),
        ("192.169.0.1", false),
        ("100.64.0.1", true),
        ("100.127.255.255", true),
        ("100.128.0.1", false),
        ("169.254.0.1", true),
        ("169.255.0.1", false),
        ("127.0.0.1", false),
        ("0.0.0.0", false),
        ("224.0.0.1", false),
        ("fc00::1", true),
        ("fdff::1", true),
        ("fe80::1", true),
        ("febf::1", true),
        ("fec0::1", false),
        ("::1", false),
        ("::", false),
        ("ff02::1", false),
        ("::ffff:192.168.1.5", true),
        ("::ffff:10.0.0.1", true),
        ("::ffff:8.8.8.8", false),
    ] {
        let parsed: IpAddr = ip.parse().unwrap();
        assert_eq!(luma_sync::is_lan_ip(parsed), allowed, "{ip}");
    }
    assert_eq!(hex_lower_encode(&[0x00, 0x0f, 0xff]), "000fff");
}
