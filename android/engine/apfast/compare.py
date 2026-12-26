"""원래 libavfilter.so와 새 것을 비교한다. 쓰는 법: PATH에 NDK의 llvm 도구를 넣고 python -I compare.py 원래.so 새.so"""
import hashlib, re, struct, subprocess, sys
def run(*a): return subprocess.check_output(a, text=True, encoding="utf-8")
def info(so):
    b = open(so, "rb").read(); r = {}
    ph, sh = struct.unpack_from("<QQ", b, 32); np = struct.unpack_from("<H", b, 56)[0]; ns = struct.unpack_from("<H", b, 60)[0]
    segs = [struct.unpack_from("<IIQQQQQQ", b, ph + 56 * i) for i in range(np)]
    off = lambda x: next(o + x - v for t, _, o, v, _, z, _, _ in segs if t == 1 and v <= x < v + z)
    rel = {}
    for i in range(ns):
        _, t, _, _, o, z, *_ = struct.unpack_from("<IIQQQQIIQQ", b, sh + 64 * i)
        if t == 4: rel.update({a: v for a, k, v in struct.iter_unpack("<QQq", b[o:o + z]) if k & 0xffffffff == 1027})
    s = run("llvm-objdump", "--disassemble-symbols=av_filter_iterate", so)
    count = int(re.search(r"cmp\s+x\d+, #(0x\w+)", s)[1], 16)
    m = re.search(r"adr\s+x\d+, (0x\w+)", s)
    table = int(m[1], 16) if m else int(re.search(r"adrp\s+x\d+, (0x\w+)", s)[1], 16) + int(re.search(r"add\s+x\d+, x\d+, #(0x\w+)", s)[1], 16)
    name = lambda n: b[(p := off(rel[rel[table + 8 * n]])):b.index(0, p)].decode()
    r["필터 이름과 순서"] = [name(n) for n in range(count)]
    dyn = [x.split() for x in run("llvm-readelf", "--dyn-syms", "-W", so).splitlines() if re.match(r"\s*\d+:", x)]
    r["공개 심볼(판 번호 포함)"] = sorted((x[7], x[3]) for x in dyn if len(x) > 7 and x[6] != "UND")
    r["밖에서 가져오는 심볼"] = sorted(x[7] for x in dyn if len(x) > 7 and x[6] == "UND")
    d = run("llvm-readelf", "-dW", so)
    r["필요한 라이브러리와 순서"] = re.findall(r"NEEDED\).*\[(.*)\]", d)
    r["SONAME"] = re.findall(r"SONAME\).*\[(.*)\]", d); r["FLAGS"] = re.findall(r"\(FLAGS\w*\)\s+(.*)", d)
    r["LOAD 정렬"] = [hex(x[7]) for x in segs if x[0] == 1]; r["LOAD 권한"] = [x[1] for x in segs if x[0] == 1]
    r["RELRO가 끝나는 곳의 16KB 나머지"] = [(x[3] + x[6]) % 16384 for x in segs if x[0] == 0x6474e552]
    r["실행 가능한 스택"] = [x[1] & 1 for x in segs if x[0] == 0x6474e551]
    note = b[b.index(b"Android\0") + 8:]; r["API 수준"] = struct.unpack_from("<I", note)[0]; r["NDK"] = note[4:68].split(b"\0")[0].decode()
    r["configure 글자"] = [v.decode() for v in b.split(b"\0") if b"--target-os=android" in v]; r["심볼표 .symtab"] = ".symtab" in run("llvm-readelf", "-SW", so)
    r["크기"] = len(b); r["SHA-256"] = hashlib.sha256(b).hexdigest()
    return r
a, c = info(sys.argv[1]), info(sys.argv[2])
for k in a:
    n = f"{len(a[k])}개" if isinstance(a[k], list) and len(a[k]) > 8 else (a[k] if len(str(a[k])) < 130 else "")
    print(f"{'같음' if a[k] == c[k] else '다름'}  {k}: {n}" + ("" if a[k] == c[k] else f" -> {c[k] if not isinstance(c[k], list) else (sorted(set(a[k]) - set(c[k])), sorted(set(c[k]) - set(a[k])))}"))
