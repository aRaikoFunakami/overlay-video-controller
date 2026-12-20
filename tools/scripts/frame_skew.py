# frame_skew.py A.mkv CLOCK_A TC_A B.mkv CLOCK_B TC_B [start_s=1 dur_s=3]   start_s may be "A,B": the recordings
# need not start together, only the shared clock links them : playback skew between two devices (devlog 17)
#
# Inputs are scrcpy recordings of each device playing the same 60 fps video with a timecode (HH:MM:SS:FF) while the
# app shows the shared clock in ms (ClockOverlay). CLOCK_* / TC_* are crop boxes "w:h:x:y" in the recording's pixels.
# Every recorded frame pairs "video position" with "shared time when this frame was drawn", so scrcpy's own delay does
# not matter. offset = video position - shared time; skew = offset A - offset B (+ = A ahead).
# ponytail: tesseract OCR per frame; unreadable frames are skipped. Resolution is one video frame (16.7 ms) per sample.
import re, subprocess, sys, tempfile, statistics
from pathlib import Path

FPS = 60
TC = re.compile(r"(\d\d):(\d\d):(\d\d):(\d\d)")

def ocr(pngs):
    """Text of each image (one tesseract run per image: about 0.15 s each)."""
    out = []
    for p in pngs:
        r = subprocess.run(["tesseract", str(p), "-", "--psm", "7", "-c", "tessedit_char_whitelist=0123456789:"],
                           capture_output=True, text=True)
        out.append(r.stdout.strip())
    return out

def offsets(mkv, clock_box, tc_box, start, dur):
    d = Path(tempfile.mkdtemp())
    for name, box in (("c", clock_box), ("t", tc_box)):
        subprocess.run(["ffmpeg", "-v", "error", "-ss", str(start), "-t", str(dur), "-i", mkv, "-fps_mode", "passthrough",
                        "-vf", f"crop={box}", str(d / f"{name}_%04d.png")], check=True)
    cs, ts = sorted(d.glob("c_*.png")), sorted(d.glob("t_*.png"))
    res = []
    for c, t in zip(ocr(cs), ocr(ts)):
        m = TC.search(t)
        if not (c.isdigit() and len(c) == 7 and m):
            continue
        h, mi, s, f = map(int, m.groups())
        video_ms = ((h * 60 + mi) * 60 + s) * 1000 + f * 1000 / FPS
        res.append(video_ms - int(c))
    return res, len(cs)

def wrap(ms):  # the overlay shows the shared ms modulo 10^7
    return (ms + 5e6) % 1e7 - 5e6

def main():
    a, b = sys.argv[1:4], sys.argv[4:7]
    start, dur = (sys.argv[7:9] or ["1", "3"])
    sa, sb = (float(x) for x in (start.split(",") * 2)[:2])
    oa, na = offsets(*a, sa, float(dur))
    ob, nb = offsets(*b, sb, float(dur))
    ma, mb = statistics.median(oa), statistics.median(ob)
    print(f"A: {len(oa)}/{na} frames read, offset median {ma:.1f} ms (spread {max(oa) - min(oa):.1f})")
    print(f"B: {len(ob)}/{nb} frames read, offset median {mb:.1f} ms (spread {max(ob) - min(ob):.1f})")
    skew = wrap(ma - mb)
    print(f"skew A - B = {skew:+.1f} ms = {skew / (1000 / FPS):+.2f} frames  (+ = A ahead)")

if __name__ == "__main__":
    assert wrap(9_999_990 - 5) == -15 and wrap(20.0) == 20.0  # self-check of the modulo handling
    main()
