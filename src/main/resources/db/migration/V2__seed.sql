INSERT INTO plans (id, code, concurrent_limit, display_name) VALUES
    (1, 'BASIC', 1, '베이직 (1대)'),
    (2, 'STANDARD', 2, '스탠다드 (2대)'),
    (3, 'PREMIUM', 4, '프리미엄 (4대)');

INSERT INTO accounts (id, plan_id, display_name) VALUES
    ('user-limit-1', 1, '한도 1 테스트 계정'),
    ('user-limit-2', 2, '한도 2 테스트 계정'),
    ('user-limit-4', 3, '한도 4 테스트 계정'),
    ('user-a', 1, '추가 계정 A'),
    ('user-b', 2, '추가 계정 B'),
    ('user-c', 3, '추가 계정 C');

-- live-kickoff: 캐시 스탬피드 시나리오의 인기 라이브 핫키
INSERT INTO contents (id, title, content_type, manifest_url, live_start_at) VALUES
    ('live-kickoff', '파이널 킥오프 라이브', 'LIVE', 'https://manifest.example.local/live-kickoff/master.m3u8', '2026-11-28 20:00:00'),
    ('vod-sample', '샘플 VOD', 'VOD', 'https://manifest.example.local/vod-sample/master.m3u8', NULL);
