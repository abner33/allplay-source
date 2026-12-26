"""두 ELF 파일을 구역별로 비교한다. 쓰는 법: python -I sections.py 원래.so 새.so"""
import struct, sys
def load(p):
    b = open(p, "rb").read(); sh = struct.unpack_from("<Q", b, 40)[0]; n, x = struct.unpack_from("<HH", b, 60)
    s = [struct.unpack_from("<IIQQQQIIQQ", b, sh + 64 * i) for i in range(n)]; t = s[x][4]
    return {b[t + q[0]:b.index(0, t + q[0])].decode(): (q[1], q[3], q[4], q[5], b[q[4]:q[4] + q[5]] if q[1] != 8 else b"") for q in s}, b
(a, ab), (c, cb) = load(sys.argv[1]), load(sys.argv[2])
for k in list(a) + [k for k in c if k not in a]:
    if not k: continue
    if k not in a or k not in c: print(f"{k:22} 한쪽에만 있음"); continue
    x, y = a[k], c[k]
    d = [i for i in range(min(len(x[4]), len(y[4]))) if x[4][i] != y[4][i]]
    print(f"{k:22} 주소 {x[1]:#x} {y[1]:#x}  크기 {x[3]} {y[3]}  {'같음' if x[1:] == y[1:] else f'다른 바이트 {len(d)}, 처음 {d[:3]}'}")
print("전체", "같음" if ab == cb else "다름", len(ab), len(cb))
