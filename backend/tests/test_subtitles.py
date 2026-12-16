from msd.subtitles import episode_key, is_subtitle, is_video, lang_code, match_subtitles, normalize, parse_sub_name


def test_extensions_cover_the_required_formats():
    for e in ("srt", "ass", "ssa", "sub", "idx", "vtt", "smi", "sup"):
        assert is_subtitle(f"x.{e}") and is_subtitle(f"X.{e.upper()}")
    assert is_video("a.mkv") and is_video("a.MP4") and not is_video("a.txt")


def test_language_suffix_parsing():
    assert parse_sub_name("Movie.2020.en.srt")["lang"] == "eng"
    assert parse_sub_name("Movie.2020.eng.forced.srt") == {"stem": "Movie.2020", "lang": "eng", "lang_raw": "eng",
                                                           "forced": True, "sdh": False, "default": False, "commentary": False}
    assert parse_sub_name("Show - 01.fr-FR.ass")["lang"] == "fre"
    assert parse_sub_name("Show - 01 [Spanish].srt")["lang"] == "spa"
    assert parse_sub_name("Show S01E02.pt-BR.sdh.srt")["sdh"] is True
    p = parse_sub_name("Subs/Movie/2_English.srt")
    assert p["lang"] == "eng" and p["stem"] == ""
    assert lang_code("zh-Hans") == "chi" and lang_code("klingon") is None


def test_episode_keys():
    assert episode_key("Show.S01E08.1080p.mkv") == (1, 8)
    assert episode_key("Show 1x08.mkv") == (1, 8)
    assert episode_key("[Group] Show - 08 [1080p].mkv") == (None, 8)
    assert episode_key("Show Episode 8.mkv") == (None, 8)
    assert episode_key("Movie.2020.1080p.mkv") is None


def test_exact_name_and_language_suffix():
    r = match_subtitles(["A/Movie.mkv"], ["A/Movie.en.srt", "A/Movie.fr.srt", "A/Movie.es.forced.srt"])
    m = r["matches"]["A/Movie.mkv"]
    assert {(x["lang"], x["forced"]) for x in m} == {("eng", False), ("fre", False), ("spa", True)}
    assert all(x["score"] == 100 for x in m) and not r["unmatched"]


def test_episode_pattern_across_different_release_names():
    vids = ["S/[Grp] Show - 08 [1080p HEVC].mkv", "S/[Grp] Show - 09 [1080p HEVC].mkv"]
    subs = ["S/Show - 08.en.srt", "S/Show - 09.en.srt", "S/Show - 09.ja.ass"]
    r = match_subtitles(vids, subs)
    assert [x["path"] for x in r["matches"][vids[0]]] == ["S/Show - 08.en.srt"]
    assert sorted(x["path"] for x in r["matches"][vids[1]]) == ["S/Show - 09.en.srt", "S/Show - 09.ja.ass"]


def test_subs_folder_layouts():
    vids = ["Show/Show.S01E01.mkv", "Show/Show.S01E02.mkv"]
    subs = ["Show/Subs/Show.S01E01/2_English.srt", "Show/Subs/Show.S01E01/3_French.srt",
            "Show/Subs/Show.S01E02/2_English.srt"]
    r = match_subtitles(vids, subs)
    assert len(r["matches"][vids[0]]) == 2 and len(r["matches"][vids[1]]) == 1
    assert {x["lang"] for x in r["matches"][vids[0]]} == {"eng", "fre"}


def test_subtitle_in_subs_folder_with_video_name():
    r = match_subtitles(["Movie/Movie.mkv"], ["Movie/Subs/Movie.en.srt", "Movie/Subs/Movie.ar.srt"])
    assert len(r["matches"]["Movie/Movie.mkv"]) == 2


def test_idx_sub_pair_counts_once():
    r = match_subtitles(["a/M.mkv"], ["a/M.idx", "a/M.sub"])
    m = r["matches"]["a/M.mkv"]
    assert len(m) == 1 and m[0]["path"] == "a/M.idx" and m[0]["companion"] == "a/M.sub" and not r["unmatched"]


def test_different_seasons_do_not_cross_match():
    r = match_subtitles(["S/Show.S01E01.mkv"], ["S/Show.S02E01.en.srt"])
    assert r["matches"]["S/Show.S01E01.mkv"] == [] or r["matches"]["S/Show.S01E01.mkv"][0]["score"] < 80
    assert r["unmatched"] == ["S/Show.S02E01.en.srt"] or r["ambiguous"] == []


def test_unrelated_file_stays_unmatched_and_other_folder_is_ignored():
    r = match_subtitles(["a/One.mkv", "a/Two.mkv"], ["a/Notes.srt", "b/One.en.srt"])
    assert set(r["unmatched"]) == {"a/Notes.srt", "b/One.en.srt"}
    assert all(not v for v in r["matches"].values())


def test_single_video_takes_a_stray_sub_in_its_folder():
    r = match_subtitles(["a/Film.mkv"], ["a/English.srt"])
    m = r["matches"]["a/Film.mkv"]
    assert len(m) == 1 and m[0]["lang"] == "eng" and m[0]["score"] == 40


def test_ambiguous_when_two_videos_match_equally():
    r = match_subtitles(["a/Show - 05 (A).mkv", "a/Show - 05 (B).mkv"], ["a/Show - 05.en.srt"])
    assert r["ambiguous"] == ["a/Show - 05.en.srt"]


def test_normalize_strips_release_noise():
    assert normalize("Show.Name.S01E01.1080p.WEB-DL.x264-GRP") == "show name s01e01 grp"
