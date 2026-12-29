mod common;

use common::{sorted_json_files, sync_fixtures_dir};
use luma_sync::{merge, SyncEnvelope};
use serde::Deserialize;

#[derive(Debug, Deserialize)]
struct MergeFixture {
    name: String,
    local: SyncEnvelope,
    remote: SyncEnvelope,
    merged: SyncEnvelope,
}

/// 直接读取 `docs/fixtures/sync/` 下全部 v1 共享 fixtures（不修改、不复制），
/// 断言 `merge(local, remote, now) == merged`（按模型/规范形语义比较），并检查
/// 幂等与 dataset 交换律。
#[test]
fn all_v1_shared_sync_fixtures_match() {
    let dir = sync_fixtures_dir();
    let files = sorted_json_files(&dir);
    assert_eq!(
        files.len(),
        11,
        "docs/fixtures/sync should contain all 11 shared fixtures, got {files:?}"
    );

    for file in &files {
        let path = dir.join(file);
        let bytes = std::fs::read(&path).unwrap();
        let fixture: MergeFixture = serde_json::from_slice(&bytes)
            .unwrap_or_else(|error| panic!("failed to parse {file}: {error}"));
        let now = fixture.local.synced_at.max(fixture.remote.synced_at) + 86_400.0;

        let merged = merge(&fixture.local, &fixture.remote, now);
        assert_eq!(
            merged.canonical_json(),
            fixture.merged.canonical_json(),
            "[{file} / {}] merged envelope differs",
            fixture.name
        );

        // 头部字段原样保留 local（协议 §8.2），仅 datasets 被替换。
        assert_eq!(merged.protocol, fixture.local.protocol);
        assert_eq!(merged.device_id, fixture.local.device_id);
        assert_eq!(merged.device_name, fixture.local.device_name);
        assert_eq!(merged.platform, fixture.local.platform);
        assert_eq!(merged.app_version, fixture.local.app_version);
        assert_eq!(merged.synced_at, fixture.local.synced_at);
        assert_eq!(merged.transfer_port, fixture.local.transfer_port);

        // 幂等：merge(A, merge(A, B)) == merge(A, B)。
        let merged_twice = merge(&fixture.local, &merged, now);
        assert_eq!(
            merged_twice.canonical_json(),
            merged.canonical_json(),
            "[{file} / {}] merge is not idempotent",
            fixture.name
        );

        // 输入顺序无关（dataset 结果相同；头部按规范随 local）。
        let swapped = merge(&fixture.remote, &fixture.local, now);
        let mut normalized = merged.clone();
        normalized.datasets = swapped.datasets;
        assert_eq!(
            normalized.canonical_json(),
            fixture.merged.canonical_json(),
            "[{file} / {}] datasets depend on input order",
            fixture.name
        );
    }
}
