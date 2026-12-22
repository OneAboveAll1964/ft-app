import json
import os
import subprocess
import sys

import numpy as np
from scipy.ndimage import minimum_filter1d, uniform_filter1d
from scipy.signal import butter, resample_poly, sosfilt

SR = 48000
K = np.array([
    [1.53512485958697, -2.69169618940638, 1.19839281085285, 1.0, -1.69065929318241, 0.73248077421585],
    [1.0, -2.0, 1.0, 1.0, -1.99004745483398, 0.99007225036621],
])


def read(path, channels, chain='anull'):
    cmd = ['ffmpeg', '-nostdin', '-loglevel', 'error', '-i', path, '-vn', '-af', chain, '-ar', str(SR), '-ac', str(channels), '-f', 'f32le', '-']
    return np.frombuffer(subprocess.run(cmd, check=True, capture_output=True).stdout, '<f4').reshape(-1, channels).astype(float)


def loudness(x):
    y = sosfilt(K, x, axis=0)
    size, hop = int(0.4 * SR), int(0.1 * SR)
    e = np.array([(y[i:i + size] ** 2).mean(0).sum() for i in range(0, max(1, len(y) - size + 1), hop)])
    level = -0.691 + 10 * np.log10(e + 1e-20)
    gate = -0.691 + 10 * np.log10(e[level > -70].mean()) - 10
    return -0.691 + 10 * np.log10(e[level > max(-70, gate)].mean())


def compress(x, threshold=-24, ratio=2.2, attack=0.008, release=0.14):
    level = 10 * np.log10(uniform_filter1d(x[:, 0] ** 2, int(0.01 * SR)) + 1e-12)
    want = -np.maximum(0, level - threshold) * (1 - 1 / ratio)
    up, down = np.exp(-1 / (attack * SR)), np.exp(-1 / (release * SR))
    gain, last = np.empty_like(want), 0.0
    for i, v in enumerate(want):
        k = up if v < last else down
        last = v + (last - v) * k
        gain[i] = last
    return x * (10 ** (gain / 20))[:, None]


def limit(x, ceiling, lookahead=0.004, release=0.09):
    peak = np.abs(resample_poly(x, 4, 1, axis=0)).max(1)[:len(x) * 4].reshape(len(x), 4).max(1)
    need = np.minimum(1.0, 10 ** (ceiling / 20) / np.maximum(peak, 1e-12))
    m = max(1, int(lookahead * SR / 2))
    held = minimum_filter1d(need, size=4 * m + 1)
    smooth = uniform_filter1d(held, size=2 * m + 1)
    k, out, last = np.exp(-1 / (release * SR)), np.empty_like(smooth), 1.0
    for i, v in enumerate(smooth):
        last = v if v < last else v + (last - v) * k
        out[i] = last
    return x * out[:, None], 20 * np.log10(out.min())


def ramp(n, spans, depth, attack=0.3, release=0.7, join=1.4):
    merged = []
    for a, b in spans:
        if merged and a - merged[-1][1] < join:
            merged[-1][1] = b
        else:
            merged.append([a, b])
    t, down = np.arange(n) / SR, np.zeros(n)
    for a, b in merged:
        rise = np.clip((t - (a - attack)) / attack, 0, 1)
        fall = np.clip(((b + release) - t) / release, 0, 1)
        down = np.maximum(down, np.minimum(rise, fall))
    return 10 ** (depth * (0.5 - 0.5 * np.cos(np.pi * down)) / 20)


def main(path):
    root = os.path.dirname(os.path.abspath(path))
    plan = json.load(open(path))
    here = lambda p: os.path.join(root, os.path.expanduser(p))
    tempo = plan.get('tempo', 1)
    raw = read(here(plan['voice']), 1)
    raw = sosfilt(butter(2, 80, 'hp', fs=SR, output='sos'), raw, axis=0)
    beds = [(read(here(b['file']), 2), b['duck']) for b in plan['beds']]
    n = round(plan['seconds'] * SR) if 'seconds' in plan else max(len(b) for b, _ in beds)
    voice, spans, parts = np.zeros((n, 1)), [], []
    for line in plan['lines']:
        part = raw[int(line['from'] * SR):int(line['to'] * SR)].copy()
        edge = int(0.02 * SR)
        part[:edge] *= np.linspace(0, 1, edge)[:, None]
        part[-edge:] *= np.linspace(1, 0, edge)[:, None]
        if tempo != 1:
            cmd = ['ffmpeg', '-nostdin', '-loglevel', 'error', '-f', 'f32le', '-ar', str(SR), '-ac', '1', '-i', '-', '-af', f'{plan.get("stretch", "atempo")}={"tempo=" if plan.get("stretch") else ""}{tempo}', '-f', 'f32le', '-']
            part = np.frombuffer(subprocess.run(cmd, input=part.astype('<f4').tobytes(), check=True, capture_output=True).stdout, '<f4').reshape(-1, 1).astype(float)
        parts.append(compress(part))
    levels = [loudness(p) for p in parts]
    middle = float(np.median(levels))
    for line, part, level in zip(plan['lines'], parts, levels):
        part = part * 10 ** ((plan['voice_lufs'] - middle + 0.7 * (middle - level)) / 20)
        i = round(line['at'] * SR)
        end = min(n, i + len(part))
        voice[i:end] += part[:end - i]
        spans.append((line['at'], end / SR))
        print(f"{line['at']:7.2f} -> {end / SR:7.2f}  {level - middle:+5.1f} dB  {line['text']}")
    mix = np.repeat(voice, 2, axis=1) / np.sqrt(2)
    for bed, duck in beds:
        bed = np.pad(bed, ((0, max(0, n - len(bed))), (0, 0)))[:n]
        under = bed * ramp(n, spans, duck)[:, None]
        inside = np.zeros(n, bool)
        for a, b in spans:
            inside[int(a * SR):int(b * SR)] = True
        print(f"bed {loudness(bed):6.1f} LUFS, {loudness(under[inside]):6.1f} under the voice at {loudness(np.repeat(voice[inside], 2, axis=1) / np.sqrt(2)):6.1f}")
        mix += under
    for _ in range(3):
        mix *= 10 ** ((plan['lufs'] - loudness(mix)) / 20)
        mix, most = limit(mix, plan['peak'])
    peak = 20 * np.log10(np.abs(resample_poly(mix, 4, 1, axis=0)).max())
    print(f"mix {loudness(mix):.1f} LUFS, true peak {peak:.1f} dB, limiter at most {most:.1f} dB, {n / SR:.2f} s")
    cmd = ['ffmpeg', '-nostdin', '-y', '-loglevel', 'error', '-f', 'f32le', '-ar', str(SR), '-ac', '2', '-i', '-', '-c:a', 'pcm_s24le', here(plan['out'])]
    subprocess.run(cmd, input=mix.astype('<f4').tobytes(), check=True)


main(sys.argv[1])
