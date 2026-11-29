"""电脑曲库 HTTP 合同：只用临时曲库和访问密钥，不加载 QQ 音乐导入服务。"""

import base64
import hashlib
import os
import tempfile
import unittest
from pathlib import Path

from fastapi import FastAPI
from fastapi.testclient import TestClient
from mutagen.flac import FLAC, Picture
from mutagen.id3 import APIC, ID3, TALB, TIT2, TPE1

from library_index import LibraryIndex
from pc_library import library_router
from test_library_files import minimal_flac


class PcLibraryHttpTest(unittest.TestCase):
    TRACKS = "/api/library/tracks"
    EVIDENCE = "/api/library/evidence"
    PLAYLISTS = "/api/library/playlists"
    KEY = "a" * 64
    AUTH = {"Authorization": f"Bearer {KEY}"}

    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.sandbox = Path(directory.name).resolve()
        self.root = self.sandbox / "曲库目录" / "library"
        self.root.mkdir(parents=True)
        self.key_file = self.sandbox / ".library_access_key"
        self.key_file.write_text(self.KEY, encoding="ascii")
        self.index = LibraryIndex(self.root)

    def app(self):
        app = FastAPI()
        app.include_router(library_router(self.index, self.key_file))
        return app

    def client(self):
        return TestClient(self.app())

    def test_both_routes_require_access_key_before_checking_index(self):
        with self.client() as client:
            for url in (self.TRACKS, f"{self.TRACKS}/{'0' * 64}/audio"):
                with self.subTest(url=url):
                    for headers in ({}, {"Authorization": "Bearer wrong"},
                                    {"X-Pulsar-Key": self.KEY}, {"Authorization": f"Basic {self.KEY}"}):
                        denied = client.get(url, headers=headers)
                        self.assertEqual(401, denied.status_code)
                        self.assertEqual("Bearer", denied.headers.get("WWW-Authenticate"))
                    self.assertEqual(503, client.get(url, headers=self.AUTH).status_code)

    def test_paired_device_edits_new_playlist_and_saved_order_survives_restart(self):
        files = [self.make_track(f"专辑/{name}.flac", title=name) for name in ("甲", "乙", "丙")]
        original_audio = [file.read_bytes() for file in files]
        self.index.refresh()
        with self.client() as client:
            self.assertEqual({"playlists": []}, client.get(self.PLAYLISTS, headers=self.AUTH).json())
            created = client.post(self.PLAYLISTS, headers=self.AUTH, json={"name": "通勤"})
            self.assertEqual(201, created.status_code)
            playlist = created.json()
            self.assertEqual("通勤", playlist["name"])
            self.assertEqual([], playlist["track_ids"])
            url = f"{self.PLAYLISTS}/{playlist['id']}"
            ids = {row["title"]: row["id"] for row in client.get(self.TRACKS, headers=self.AUTH).json()["tracks"]}
            added = [ids["甲"], ids["乙"], ids["丙"]]
            saved = client.put(url, headers=self.AUTH, json={"track_ids": added, "previous_track_ids": []})
            self.assertEqual(200, saved.status_code)
            self.assertEqual(added, saved.json()["track_ids"])
            ordered = [ids["丙"], ids["甲"]]
            for wrong in ({}, {"Authorization": "Bearer wrong"}, {"X-Pulsar-Key": self.KEY}):
                self.assertEqual(401, client.get(self.PLAYLISTS, headers=wrong).status_code)
                self.assertEqual(401, client.post(self.PLAYLISTS, headers=wrong, json={"name": "其他"}).status_code)
                self.assertEqual(401, client.put(url, headers=wrong, json={"track_ids": [], "previous_track_ids": added}).status_code)
            stale = client.put(url, headers=self.AUTH, json={"track_ids": [], "previous_track_ids": []})
            self.assertEqual(409, stale.status_code)
            self.assertEqual(added, client.get(self.PLAYLISTS, headers=self.AUTH).json()["playlists"][0]["track_ids"])
            self.assertEqual(200, client.put(url, headers=self.AUTH, json={"track_ids": ordered, "previous_track_ids": added}).status_code)
            retry = client.put(url, headers=self.AUTH, json={"track_ids": ordered, "previous_track_ids": added})
            self.assertEqual(200, retry.status_code)
            for invalid in ([ids["甲"], ids["甲"]], ["e" * 64]):
                with self.subTest(invalid=invalid):
                    self.assertEqual(422, client.put(url, headers=self.AUTH, json={
                        "track_ids": invalid, "previous_track_ids": ordered,
                    }).status_code)

        self.index = LibraryIndex(self.root)
        self.index.refresh()
        with self.client() as restarted:
            self.assertEqual({"playlists": [{**playlist, "track_ids": ordered}]},
                             restarted.get(self.PLAYLISTS, headers=self.AUTH).json())
        self.assertEqual(original_audio, [file.read_bytes() for file in files])

    def test_discover_starts_with_no_history_and_lists_added_tracks(self):
        self.make_track("专辑/01 歌曲.flac", title="已添加")
        self.index.refresh()
        with self.client() as client:
            track_id = client.get(self.TRACKS, headers=self.AUTH).json()["tracks"][0]["id"]
            for section, expected in (("recently-added", [track_id]), ("recently-played", []), ("most-played", [])):
                with self.subTest(section=section):
                    url = f"/api/library/discover/{section}"
                    self.assertEqual(401, client.get(url).status_code)
                    response = client.get(url, headers=self.AUTH)
                    self.assertEqual(200, response.status_code)
                    self.assertEqual({"track_ids": expected}, response.json())

    def test_playback_history_keeps_recent_and_frequent_order_after_restart(self):
        files = [self.make_track(f"专辑/{title}.flac", title=title) for title in ("甲", "乙", "未播放")]
        original = [file.read_bytes() for file in files]
        self.index.refresh()
        with self.client() as client:
            ids = {row["title"]: row["id"] for row in client.get(self.TRACKS, headers=self.AUTH).json()["tracks"]}
            for number, title in enumerate(("甲", "甲", "乙")):
                url = f"{self.TRACKS}/{ids[title]}/playback"
                start = {"event_id": f"{number:032x}", "event": "start", "position_ticks": 0}
                end = {**start, "event": "stop", "position_ticks": 50_000}
                self.assertEqual(401, client.post(url, headers={"X-Pulsar-Key": self.KEY}, json=start).status_code)
                self.assertEqual(204, client.post(url, headers=self.AUTH, json=start).status_code)
                self.assertEqual(204, client.post(url, headers=self.AUTH, json=end).status_code)
            # 重试、无对应开始的停止都不能增加次数或改变最近播放顺序。
            url = f"{self.TRACKS}/{ids['甲']}/playback"
            self.assertEqual(204, client.post(url, headers=self.AUTH, json={
                "event_id": "0" * 32, "event": "start", "position_ticks": 0,
            }).status_code)
            url = f"{self.TRACKS}/{ids['未播放']}/playback"
            self.assertEqual(204, client.post(url, headers=self.AUTH, json={
                "event_id": "8" * 32, "event": "stop", "position_ticks": 50_000,
            }).status_code)
            unknown = client.post(f"{self.TRACKS}/{'0' * 64}/playback", headers=self.AUTH, json={
                "event_id": "9" * 32, "event": "start", "position_ticks": 0,
            })
            self.assertEqual(404, unknown.status_code)

        self.index = LibraryIndex(self.root)
        self.index.refresh()
        with self.client() as client:
            for section, expected in (("recently-played", [ids["乙"], ids["甲"]]),
                                      ("most-played", [ids["甲"], ids["乙"]])):
                response = client.get(f"/api/library/discover/{section}", headers=self.AUTH)
                self.assertEqual(200, response.status_code)
                self.assertEqual({"track_ids": expected}, response.json())
        self.assertEqual(original, [file.read_bytes() for file in files])

    def test_stale_playback_version_cannot_count_for_replacement(self):
        track = self.make_track("专辑/歌曲.flac")
        self.index.refresh()
        with self.client() as client:
            row = client.get(self.TRACKS, headers=self.AUTH).json()["tracks"][0]
            before = row["revision"]
            os.utime(track, (1_800_000_000, 1_800_000_000))
            response = client.post(f"{self.TRACKS}/{row['id']}/playback", headers={**self.AUTH, "If-Match": f'"{before}"'}, json={
                "event_id": "a" * 32, "event": "start", "position_ticks": 0,
            })
            self.assertEqual(412, response.status_code)
            self.assertEqual({"track_ids": []}, client.get(
                "/api/library/discover/recently-played", headers=self.AUTH,
            ).json())

    def make_track(self, name, **tags):
        path = self.root / name
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_bytes(minimal_flac())
        if tags:
            self.write_tags(path, **tags)
        return path

    @staticmethod
    def write_tags(path, **tags):
        audio = FLAC(path)
        for name, value in tags.items():
            audio[name] = [value]
        audio.save()

    def test_authorized_list_uses_embedded_tags_without_exposing_file_paths(self):
        self.make_track("临时文件夹/01 不是标签歌名.flac", title="歌名？", artist="歌手", album="专辑")
        self.make_track("歌手二 - 另一首_H.flac")
        (self.root / "album.nfo").write_text("说明", encoding="utf-8")
        self.index.refresh()
        with self.client() as client:
            response = client.get(self.TRACKS, headers=self.AUTH)
        self.assertEqual(200, response.status_code)
        tracks = response.json()["tracks"]
        self.assertCountEqual(
            [("歌名？", "歌手", "专辑"), ("另一首", "歌手二", "")],
            [(t["title"], t["artist"], t["album"]) for t in tracks],
        )
        for track in tracks:
            self.assertEqual({"id", "title", "artist", "album", "album_artist", "revision", "has_artwork"}, set(track))
            self.assertEqual("", track["album_artist"])
            self.assertRegex(track["revision"], r"^[0-9a-f]{64}$")
            self.assertRegex(track["id"], r"^[0-9a-f]{64}$")
        self.assertEqual(len(tracks), len({track["id"] for track in tracks}))
        for private in (str(self.root), "临时文件夹", ".flac", self.KEY):
            self.assertNotIn(private, response.text)

    def test_catalog_keeps_album_artist_separate_from_track_artist(self):
        solo = self.make_track("歌手甲/专辑/01 独唱.flac", title="独唱", artist="歌手甲", album="专辑",
                               albumartist="歌手甲")
        duet = self.make_track("歌手甲/专辑/02 合唱.flac", title="合唱", artist="歌手甲 / 歌手乙", album="专辑",
                               albumartist="歌手甲")
        original = [path.read_bytes() for path in (solo, duet)]
        self.index.refresh()
        with self.client() as client:
            response = client.get(self.TRACKS, headers=self.AUTH)
        self.assertEqual(200, response.status_code)
        self.assertCountEqual(
            [("独唱", "歌手甲", "歌手甲"), ("合唱", "歌手甲 / 歌手乙", "歌手甲")],
            [(row["title"], row["artist"], row["album_artist"]) for row in response.json()["tracks"]],
        )
        self.assertEqual(original, [path.read_bytes() for path in (solo, duet)])

    def test_authorized_audio_returns_original_bytes_and_supports_seeking(self):
        track = self.make_track("歌手/专辑/01 文件.flac", title="原声")
        source = track.read_bytes()
        self.index.refresh()
        with self.client() as client:
            track_id = client.get(self.TRACKS, headers=self.AUTH).json()["tracks"][0]["id"]
            url = f"{self.TRACKS}/{track_id}/audio"
            denied = client.get(url, headers={"Range": "bytes=4-11"})
            full = client.get(url, headers=self.AUTH)
            part = client.get(url, headers={**self.AUTH, "Range": "bytes=4-11"})
            rest = client.get(url, headers={**self.AUTH, "Range": "bytes=12-"})
            unsatisfiable = client.get(url, headers={**self.AUTH, "Range": f"bytes={len(source)}-"})
        self.assertEqual(401, denied.status_code)
        self.assertEqual(200, full.status_code)
        self.assertEqual(source, full.content)
        self.assertEqual("bytes", full.headers.get("Accept-Ranges"))
        self.assertNotIn("Content-Disposition", full.headers)
        self.assertEqual(206, part.status_code)
        self.assertEqual(f"bytes 4-11/{len(source)}", part.headers["Content-Range"])
        self.assertEqual(source[4:12], part.content)
        self.assertEqual(206, rest.status_code)
        self.assertEqual(source[12:], rest.content)
        self.assertEqual(416, unsatisfiable.status_code)
        self.assertTrue(unsatisfiable.headers["Content-Range"].endswith(f"*/{len(source)}"))
        self.assertEqual(source, track.read_bytes())

    def test_artwork_requires_pairing_and_only_returns_embedded_images(self):
        png = base64.b64decode(
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAIAAACQd1PeAAAADElEQVR4nGP4z8AAAAMBAQDJ/pLvAAAAAElFTkSuQmCC"
        )
        covered = self.make_track("歌手/专辑/01 有封面.flac", title="有封面")
        self.make_track("歌手/专辑/02 无封面.flac", title="无封面")
        # 即使目录里有图片，也不能替代文件的内嵌封面。
        (covered.parent / "cover.png").write_bytes(png)
        audio = FLAC(covered)
        for kind, image in ((4, png + b"back"), (3, png)):
            picture = Picture()
            picture.type = kind
            picture.mime = "image/png"
            picture.data = image
            audio.add_picture(picture)
        audio.save()
        self.index.refresh()

        with self.client() as client:
            tracks = client.get(self.TRACKS, headers=self.AUTH).json()["tracks"]
            self.assertEqual({"有封面": True, "无封面": False}, {row["title"]: row["has_artwork"] for row in tracks})
            ids = {row["title"]: row["id"] for row in tracks}
            artwork = f"{self.TRACKS}/{ids['有封面']}/artwork"
            self.assertEqual(401, client.get(artwork).status_code)
            self.assertEqual(401, client.get(artwork, headers={"Authorization": "Bearer wrong"}).status_code)
            self.assertEqual(401, client.get(artwork, headers={"X-Pulsar-Key": self.KEY}).status_code)
            covered_row = next(row for row in tracks if row["id"] == ids["有封面"])
            headers = {**self.AUTH, "If-Match": f'"{covered_row["revision"]}"'}
            response = client.get(artwork, headers=headers)
            self.assertEqual(200, response.status_code)
            self.assertEqual("image/png", response.headers["Content-Type"])
            self.assertEqual(png, response.content)
            self.assertIn("no-store", response.headers["Cache-Control"])
            self.assertEqual(404, client.get(f"{self.TRACKS}/{ids['无封面']}/artwork", headers=self.AUTH).status_code)
            self.assertEqual(404, client.get(f"{self.TRACKS}/{'0' * 64}/artwork", headers=self.AUTH).status_code)
            original = client.get(f"{self.TRACKS}/{ids['有封面']}/audio", headers=self.AUTH)
            self.assertEqual(covered.read_bytes(), original.content)
            os.utime(covered, (1_800_000_000, 1_800_000_000))
            self.assertEqual(412, client.get(artwork, headers=headers).status_code)

    def test_mp3_artwork_uses_id3_and_bad_picture_does_not_hide_tracks(self):
        png = base64.b64decode(
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAIAAACQd1PeAAAADElEQVR4nGP4z8AAAAMBAQDJ/pLvAAAAAElFTkSuQmCC"
        )
        for title, picture in (("内嵌封面", png), ("封面链接", b"https://example.invalid/artwork.png")):
            path = self.root / f"{title}.mp3"
            # 只构造 Mutagen 可识别的 MP3 帧，不依赖 ffmpeg 或真实曲库。
            path.write_bytes((bytes.fromhex("fffb9000") + bytes(413)) * 6)
            tags = ID3()
            tags.add(TIT2(encoding=3, text=[title]))
            tags.add(TPE1(encoding=3, text=["歌手"]))
            tags.add(TALB(encoding=3, text=["专辑"]))
            tags.add(APIC(encoding=3, mime="image/png" if picture == png else "-->", type=3, data=picture))
            tags.save(path)
        self.index.refresh()
        with self.client() as client:
            rows = client.get(self.TRACKS, headers=self.AUTH).json()["tracks"]
            self.assertCountEqual(
                [("内嵌封面", "歌手", "专辑", True), ("封面链接", "歌手", "专辑", False)],
                [(row["title"], row["artist"], row["album"], row["has_artwork"]) for row in rows],
            )
            for row in rows:
                response = client.get(f"{self.TRACKS}/{row['id']}/artwork", headers=self.AUTH)
                if row["title"] == "内嵌封面":
                    self.assertEqual(200, response.status_code)
                    self.assertEqual(png, response.content)
                else:
                    self.assertEqual(404, response.status_code)

    def test_resume_only_accepts_the_original_file_revision(self):
        track = self.make_track("专辑/01 歌曲.flac")
        original = track.read_bytes()
        self.index.refresh()
        with self.client() as client:
            row = client.get(self.TRACKS, headers=self.AUTH).json()["tracks"][0]
            url = f"{self.TRACKS}/{row['id']}/audio"
            version = f'"{row["revision"]}"'
            before = client.get(url, headers={**self.AUTH, "If-Match": version, "Range": "bytes=4-11"})
            track.write_bytes(original[:-1] + b"X")
            os.utime(track, (1_800_000_000, 1_800_000_000))
            after = client.get(url, headers={**self.AUTH, "If-Match": version, "Range": "bytes=12-"})
            ordinary = client.get(url, headers=self.AUTH)
        self.assertEqual(206, before.status_code)
        self.assertEqual(version, before.headers["ETag"])
        self.assertEqual(original[4:12], before.content)
        self.assertEqual(412, after.status_code)
        self.assertEqual(200, ordinary.status_code)
        self.assertEqual(track.read_bytes(), ordinary.content)

    def test_conditioned_read_does_not_serve_a_file_replaced_after_lookup(self):
        track = self.make_track("专辑/01 歌曲.flac")
        self.index.refresh()
        lookup = self.index.audio_file
        with self.client() as client:
            row = client.get(self.TRACKS, headers=self.AUTH).json()["tracks"][0]

            def replace_after_lookup(track_id):
                result = lookup(track_id)
                replacement = track.with_suffix(".tmp")
                replacement.write_bytes(minimal_flac()[:-1] + b"X")
                replacement.replace(track)
                return result

            self.index.audio_file = replace_after_lookup
            response = client.get(f"{self.TRACKS}/{row['id']}/audio", headers={
                **self.AUTH, "If-Match": f'"{row["revision"]}"', "Range": "bytes=4-11",
            })
        self.assertEqual(412, response.status_code)

    def test_access_key_is_created_once_and_still_works_on_next_start(self):
        self.key_file.unlink()
        self.index.refresh()
        with self.client() as first:
            self.assertTrue(self.key_file.is_file())
            key = self.key_file.read_text(encoding="ascii").strip()
            self.assertRegex(key, r"^[0-9a-f]{64}$")
            auth = {"Authorization": f"Bearer {key}"}
            self.assertEqual(200, first.get(self.TRACKS, headers=auth).status_code)
        with self.client() as restarted:
            self.assertEqual(200, restarted.get(self.TRACKS, headers=auth).status_code)
        self.assertEqual(key, self.key_file.read_text(encoding="ascii").strip())

    def test_access_key_write_failure_disables_only_the_pc_library(self):
        self.key_file = self.key_file.parent / "不存在的目录" / self.key_file.name
        self.index.refresh()
        app = self.app()

        @app.get("/api/health")
        def health():
            return {"ok": True}

        with self.assertLogs("pc_library", level="WARNING") as messages, TestClient(app) as client:
            self.assertEqual({"ok": True}, client.get("/api/health").json())
            for url in (self.TRACKS, f"{self.TRACKS}/missing/audio"):
                response = client.get(url, headers=self.AUTH)
                self.assertEqual(500, response.status_code)
                self.assertNotIn(self.key_file.name, response.text)
                self.assertNotIn(self.KEY, response.text)
        self.assertIn(self.key_file.name, "\n".join(messages.output))
        self.assertNotIn(self.KEY, "\n".join(messages.output))

    def test_existing_invalid_access_key_is_not_overwritten_or_accepted(self):
        invalid_key = b"not a generated access key"
        self.key_file.write_bytes(invalid_key)
        self.index.refresh()
        with self.assertLogs("pc_library", level="WARNING") as messages, self.client() as client:
            response = client.get(self.TRACKS, headers={"Authorization": b"Bearer " + invalid_key})
        self.assertEqual(500, response.status_code)
        self.assertEqual(invalid_key, self.key_file.read_bytes())
        self.assertNotIn(invalid_key.decode("ascii"), "\n".join(messages.output))

    def test_missing_library_root_reports_not_ready_instead_of_pairing_to_an_empty_library(self):
        self.root.rmdir()
        self.index.refresh()
        with self.client() as client:
            self.assertEqual(503, client.get(self.TRACKS, headers=self.AUTH).status_code)
            self.assertEqual(503, client.get(f"{self.TRACKS}/missing/audio", headers=self.AUTH).status_code)
            self.root.mkdir()
            self.index.refresh()
            response = client.get(self.TRACKS, headers=self.AUTH)
            self.assertEqual(200, response.status_code)
            self.assertEqual({"tracks": []}, response.json())

    def test_id_survives_tag_edit_rescan_and_service_restart(self):
        track = self.make_track("专辑/01 歌曲.flac", title="原曲")
        os.utime(track, (1_700_000_000, 1_700_000_000))
        self.index.refresh()
        with self.client() as client:
            original = client.get(self.TRACKS, headers=self.AUTH).json()["tracks"][0]
            self.write_tags(track, title="改过的歌名", album="新专辑")
            self.index.refresh()
            edited = client.get(self.TRACKS, headers=self.AUTH).json()["tracks"][0]
        self.assertEqual("改过的歌名", edited["title"])
        self.assertEqual("新专辑", edited["album"])
        self.assertEqual(original["id"], edited["id"])
        self.index = LibraryIndex(self.root)
        self.index.refresh()
        with self.client() as client:
            self.assertEqual([edited], client.get(self.TRACKS, headers=self.AUTH).json()["tracks"])

    def test_unknown_or_stale_id_does_not_play(self):
        track = self.make_track("专辑/01 歌曲.flac")
        self.index.refresh()
        with self.client() as client:
            response = client.get(self.TRACKS, headers=self.AUTH)
            track_id = response.json()["tracks"][0]["id"]
            url = f"{self.TRACKS}/{track_id}/audio"
            self.assertEqual(200, client.get(url, headers=self.AUTH).status_code)
            unknown = f"{self.TRACKS}/{'0' * 64}/audio"
            self.assertEqual(404, client.get(unknown, headers=self.AUTH).status_code)
            track.unlink()
            self.assertEqual(404, client.get(url, headers=self.AUTH).status_code)

    def test_links_outside_the_library_are_not_indexed_or_played(self):
        outside = self.sandbox / "曲库目录-外部"
        outside.mkdir()
        (outside / "01 歌曲.flac").write_bytes(minimal_flac())
        track = self.make_track("专辑/01 歌曲.flac")
        self.index.refresh()
        with self.client() as client:
            track_id = client.get(self.TRACKS, headers=self.AUTH).json()["tracks"][0]["id"]
            track.unlink()
            track.parent.rmdir()
            if os.name == "nt":
                from _winapi import CreateJunction
                CreateJunction(str(outside), str(track.parent))
            else:
                track.parent.symlink_to(outside, target_is_directory=True)
            url = f"{self.TRACKS}/{track_id}/audio"
            self.assertEqual(404, client.get(url, headers=self.AUTH).status_code)
            self.index.refresh()
            self.assertEqual({"tracks": []}, client.get(self.TRACKS, headers=self.AUTH).json())


    def test_evidence_requires_access_key_and_only_reports_indexed_files(self):
        first = self.make_track("专辑/01 歌曲.flac")
        second = self.make_track("专辑/02 另一首.flac")
        second.write_bytes(minimal_flac() + b"extra")
        outside = self.sandbox / "曲库目录-外部" / "偷看.flac"
        outside.parent.mkdir()
        outside.write_bytes(minimal_flac())
        payload = {
            "paths": [str(first), str(second), str(outside), str(self.root / "不存在.flac")],
        }

        # 索引未就绪时与其它接口一致：密钥先过关，再报 503，不泄露任何内容。
        with self.client() as client:
            for headers in ({}, {"Authorization": "Bearer wrong"}):
                denied = client.post(self.EVIDENCE, json=payload, headers=headers)
                self.assertEqual(401, denied.status_code)
                self.assertEqual("Bearer", denied.headers.get("WWW-Authenticate"))
            self.assertEqual(503, client.post(self.EVIDENCE, json=payload, headers=self.AUTH).status_code)

        self.index.refresh()
        with self.client() as client:
            response = client.post(self.EVIDENCE, json=payload, headers=self.AUTH)

        self.assertEqual(200, response.status_code)
        tracks = response.json()["tracks"]
        self.assertEqual([str(first), str(second)], [track["path"] for track in tracks])
        self.assertEqual(
            [
                (len(first.read_bytes()), hashlib.sha256(first.read_bytes()).hexdigest()),
                (len(second.read_bytes()), hashlib.sha256(second.read_bytes()).hexdigest()),
            ],
            [(track["size"], track["sha256"]) for track in tracks],
        )
        self.assertRegex(tracks[0]["id"], r"^[0-9a-f]{64}$")
        for private in (self.KEY, "曲库目录-外部", "偷看"):
            self.assertNotIn(private, response.text)

    def test_evidence_follows_replaced_bytes_and_accepts_windows_path_spelling(self):
        track = self.make_track("专辑/01 歌曲.flac")
        self.index.refresh()
        before = hashlib.sha256(track.read_bytes()).hexdigest()
        spelled = str(track).upper() if os.name == "nt" else str(track)

        with self.client() as client:
            before_track = client.get(self.TRACKS, headers=self.AUTH).json()["tracks"][0]
            first = client.post(self.EVIDENCE, json={"paths": [spelled]}, headers=self.AUTH).json()["tracks"]
            info = track.stat()
            track.write_bytes(minimal_flac()[:-1] + b"X")  # 同路径、同长度、同名，字节不同
            os.utime(track, ns=(info.st_atime_ns, info.st_mtime_ns))
            same_stamp = client.post(self.EVIDENCE, json={"paths": [str(track)]}, headers=self.AUTH).json()["tracks"]
            os.utime(track, (1_800_000_000, 1_800_000_000))
            after = client.post(self.EVIDENCE, json={"paths": [str(track)]}, headers=self.AUTH).json()["tracks"]
            after_track = client.get(self.TRACKS, headers=self.AUTH).json()["tracks"][0]

        self.assertEqual(before_track["revision"], first[0]["revision"])
        self.assertNotEqual(before_track["revision"], after_track["revision"])
        self.assertEqual(after_track["revision"], after[0]["revision"])
        self.assertEqual(before_track["id"], after_track["id"])
        self.assertEqual(before, first[0]["sha256"])
        self.assertNotEqual(before, same_stamp[0]["sha256"])
        self.assertEqual(same_stamp[0]["sha256"], after[0]["sha256"])
        self.assertEqual(hashlib.sha256(track.read_bytes()).hexdigest(), after[0]["sha256"])
        self.assertEqual(len(track.read_bytes()), after[0]["size"])

    def test_evidence_rejects_oversized_or_malformed_requests(self):
        self.index.refresh()
        with self.client() as client:
            self.assertEqual(
                422, client.post(self.EVIDENCE, json={"paths": [123]}, headers=self.AUTH).status_code
            )
            self.assertEqual(
                413, client.post(self.EVIDENCE, json={"paths": ["x"] * 2001}, headers=self.AUTH).status_code
            )
            self.assertEqual({"tracks": []}, client.post(self.EVIDENCE, json={"paths": []}, headers=self.AUTH).json())


if __name__ == "__main__":
    unittest.main()
