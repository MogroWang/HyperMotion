"""CI: compile the installed (minified) SkSL and inspect CPU raster output."""
from pathlib import Path
import sys
import traceback

def report_error(kind, value, tb):
    frames = traceback.extract_tb(tb)
    msg = f'{kind.__name__}: {value} | {frames[-1].line}'
    msg = msg.replace('%', '%25').replace('\r', '%0D').replace('\n', '%0A')
    print(f'::error file=tools/render_shader.py,line={frames[-1].lineno}::{msg}', flush=True)
    sys.__excepthook__(kind, value, tb)

sys.excepthook = report_error
import skia

sys.path.insert(0, 'ksu-hypermotion/tools')
from sf_patch import minify

source = minify(Path('apk/src/assets/sf_genie.sksl').read_text())
effect = skia.RuntimeEffect.MakeForShader(source)
assert effect

def draw(x, y, left, top):
    b = skia.RuntimeEffectBuilder(effect)
    b.setChild('uContentTexture', skia.GradientShader.MakeLinear(
        [skia.Point(0, 0), skia.Point(128, 0)], [skia.ColorBLACK, skia.ColorWHITE]))
    for axis, v, offset in [('X', x, left), ('Y', y, top)]:
        dist = 1 / (1 + abs(v))
        for key, value in [('uScroll', offset / 128), ('uOverscroll', v),
                           ('uDistanceStretched', dist), ('uDistDiff', dist - 1),
                           ('uStretchAffectedDist', 1.), ('uInverseDistanceStretched', 1.)]:
            b.setUniform(key + axis, float(value))
    b.setUniform('viewportWidth', 128.)
    b.setUniform('viewportHeight', 128.)
    b.setUniform('uInterpolationStrength', .7)
    s = skia.Surface(160, 160)
    s.getCanvas().clear(skia.ColorTRANSPARENT)
    paint = skia.Paint()
    paint.setShader(b.makeShader())
    s.getCanvas().drawPaint(paint)
    return s.makeImageSnapshot().toarray()

def row(w, c):
    return 2 + (round(w * 2047) * 2048 + round(c * 2048) + 1024) / 4194304

l, t = 12 - 576 * 16384, 8 + 12 * 16384
for direction in (1, -1):
    a, b = row(1, 0), row(.45, .16)
    if direction < 0:
        a, b = b, a
    pixels = draw(direction * a, b, l, t)
    alpha = pixels[:, :, 3]
    assert not alpha[:8].any() and not alpha[:, :12].any()
    assert alpha[8, 12] == 0 and alpha[72, 76] == 255
    assert ((alpha > 0) & (alpha < 255)).any()
    widths = [(alpha[i] > 127).sum() for i in (24, 119)]
    assert direction * (int(widths[0]) - int(widths[1])) > 25, widths
    assert alpha[72, 40] == 0 and alpha[72, 110] == 255
    assert abs(int(pixels[72, 90, 0]) - 153) < 10, (direction, pixels[72, 90])
plain = draw(0, 0, 0, 0)
for v in (.4, -.4):
    stretched = draw(v, 0, 0, 0)
    assert (stretched[:, :, 3] == 255).all()
    assert abs(int(stretched[64,64,0]) - int(plain[64,64,0])) > 10
print('SkSL: two directions, center, crop, radius, coverage, sampling and stock stretch passed')
