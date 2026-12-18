#!/usr/bin/env python3
"""OFD 产物结构校验（与后端 OfdValidator 等价的独立实现）。

用法:
    python scripts/validate_ofd.py <file.ofd> [--expected-pages N]
    python scripts/validate_ofd.py --self-test   # 合成好/坏 OFD 验证校验器本身

校验: ZIP 可读且条目无重复/CRC 完好、OFD.xml 与 Document.xml 及每页
Content.xml well-formed、Pages/Page 页数与期望一致。退出码 0=通过。
"""
import argparse
import io
import sys
import zipfile
import xml.etree.ElementTree as ET


def local(tag):
    return tag.rsplit("}", 1)[-1].rsplit(":", 1)[-1]


def normalize(name):
    n = name.replace("\\", "/")
    while n.startswith("./"):
        n = n[2:]
    return n[1:] if n.startswith("/") else n


def resolve(doc_dir, loc):
    if not loc or not loc.strip():
        return None
    combined = normalize(loc) if loc.startswith("/") else doc_dir + normalize(loc)
    parts = []
    for part in combined.split("/"):
        if part in ("", "."):
            continue
        if part == "..":
            if not parts:
                return None
            parts.pop()
        else:
            parts.append(part)
    return "/".join(parts)


def validate(path, expected_pages=0):
    """返回页数；校验失败抛 ValueError。"""
    try:
        zf = zipfile.ZipFile(path)
    except Exception as e:
        raise ValueError(f"不是可读的 ZIP/OFD 容器: {e}")
    with zf:
        names = {}
        for info in zf.infolist():
            if info.is_dir():
                continue
            key = normalize(info.filename)
            if key in names:
                raise ValueError(f"存在重复条目: {info.filename}")
            names[key] = info
            try:
                with zf.open(info) as fh:
                    while fh.read(65536):
                        pass
            except Exception as e:
                raise ValueError(f"条目损坏（{info.filename}）: {e}")

        def parse_xml(name):
            key = normalize(name)
            if key not in names:
                raise ValueError(f"缺少关键条目: {name}")
            try:
                return ET.fromstring(zf.read(names[key]))
            except Exception as e:
                raise ValueError(f"XML 不合法（{name}）: {e}")

        ofd_xml = parse_xml("OFD.xml")
        doc_root = None
        for el in ofd_xml.iter():
            if local(el.tag) == "DocRoot" and el.text and el.text.strip():
                doc_root = el.text.strip()
                break
        if not doc_root or normalize(doc_root) not in names:
            doc_root = next((n for n in names
                             if n.endswith("/Document.xml") or n == "Document.xml"), None)
        if not doc_root:
            raise ValueError("缺少 Document.xml")
        doc_root = normalize(doc_root)
        doc_xml = parse_xml(doc_root)
        doc_dir = doc_root.rsplit("/", 1)[0] + "/" if "/" in doc_root else ""

        page_locs = []

        def collect(el):
            if local(el.tag) == "Page":
                page_locs.append((el.get("BaseLoc") or "").strip())
                return
            for child in el:
                collect(child)

        collect(doc_xml)
        if not page_locs:
            raise ValueError("Document.xml 中没有 Pages/Page（零页）")
        for loc in page_locs:
            resolved = resolve(doc_dir, loc)
            if not resolved or resolved not in names:
                raise ValueError(f"页面条目缺失: {loc}（解析为 {resolved}）")
            parse_xml(resolved)
        if expected_pages > 0 and len(page_locs) != expected_pages:
            raise ValueError(f"页数与源文件不一致: 产物 {len(page_locs)} 页，"
                             f"源文件 {expected_pages} 页")
        return len(page_locs)


def make_ofd(pages=2, break_what=None):
    buf = io.BytesIO()
    with zipfile.ZipFile(buf, "w") as zf:
        if break_what != "no_ofd_xml":
            zf.writestr("OFD.xml",
                        '<?xml version="1.0" encoding="UTF-8"?>'
                        '<ofd:OFD xmlns:ofd="http://www.ofdspec.org/2016">'
                        '<ofd:DocBody><ofd:DocRoot>Doc_0/Document.xml</ofd:DocRoot>'
                        '</ofd:DocBody></ofd:OFD>')
        page_els = "".join(
            f'<ofd:Page ID="{i}" BaseLoc="Pages/Page_{i}/Content.xml"/>'
            for i in range(pages))
        doc = ('<?xml version="1.0" encoding="UTF-8"?>'
               '<ofd:Document xmlns:ofd="http://www.ofdspec.org/2016">'
               f'<ofd:Pages>{page_els}</ofd:Pages></ofd:Document>')
        if break_what == "bad_doc_xml":
            doc = doc[:-20]
        zf.writestr("Doc_0/Document.xml", doc)
        for i in range(pages):
            if break_what == "missing_page" and i == pages - 1:
                continue
            content = ('<?xml version="1.0" encoding="UTF-8"?>'
                       '<ofd:Page xmlns:ofd="http://www.ofdspec.org/2016">'
                       '<ofd:Content/></ofd:Page>')
            if break_what == "bad_page_xml" and i == 0:
                content = content[:-15]
            zf.writestr(f"Doc_0/Pages/Page_{i}/Content.xml", content)
    return buf.getvalue()


def self_test():
    import os
    import tempfile
    cases = [
        ("正常 3 页", make_ofd(3), 3, True),
        ("页数不符", make_ofd(3), 2, False),
        ("零页", make_ofd(0), 0, False),
        ("缺 OFD.xml", make_ofd(2, "no_ofd_xml"), 2, False),
        ("Document.xml 损坏", make_ofd(2, "bad_doc_xml"), 2, False),
        ("缺页面条目", make_ofd(2, "missing_page"), 2, False),
        ("页面 XML 损坏", make_ofd(2, "bad_page_xml"), 2, False),
        ("非 ZIP", b"not a zip at all", 0, False),
        ("截断 ZIP", make_ofd(2)[:40], 0, False),
    ]
    failed = 0
    for name, data, expected, should_pass in cases:
        with tempfile.NamedTemporaryFile(suffix=".ofd", delete=False) as fh:
            fh.write(data)
            path = fh.name
        try:
            pages = validate(path, expected)
            ok, detail = should_pass, f"通过（{pages} 页）"
        except ValueError as e:
            ok, detail = not should_pass, f"拒绝: {e}"
        finally:
            os.unlink(path)
        print(f"{'PASS' if ok else 'FAIL'}  {name}: {detail}")
        failed += 0 if ok else 1
    print("self-test:", "全部通过" if not failed else f"{failed} 项失败")
    return 1 if failed else 0


def main():
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("ofd", nargs="?")
    ap.add_argument("--expected-pages", type=int, default=0)
    ap.add_argument("--self-test", action="store_true")
    args = ap.parse_args()
    if args.self_test:
        return self_test()
    if not args.ofd:
        ap.error("需要 OFD 文件路径（或 --self-test）")
    try:
        pages = validate(args.ofd, args.expected_pages)
    except ValueError as e:
        print(f"校验失败: {args.ofd} - {e}", file=sys.stderr)
        return 1
    print(f"校验通过: {args.ofd}（{pages} 页）")
    return 0


if __name__ == "__main__":
    sys.exit(main())
