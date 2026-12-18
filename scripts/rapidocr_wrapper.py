#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
RapidOCR 高性能OCR包装脚本
支持PP-OCRv6（默认）、PP-OCRv5和PP-OCRv4模型自动切换
v6 为百度飞桨 PP-OCRv6 medium（检测+识别），模型文件缺失时依次回退 v5、v4
完全离线运行，无需PaddlePaddle

用法:
    python rapidocr_wrapper.py <img1> [img2] ...
    python rapidocr_wrapper.py --test              # 测试模式
    python rapidocr_wrapper.py --version           # 显示版本信息

环境变量:
    RAPIDOCR_MODEL_DIR: 自定义模型目录
    RAPIDOCR_MODEL_VERSION: 首选 v6（默认）/ v5 / v4，文件缺失时自动回退，非法值忽略并自动检测
    RAPIDOCR_THREAD_NUM: 推理线程数（默认4）

输出格式（与paddleocr_wrapper.py兼容）:
    {
        "pages": [
            [{"text": "...", "text_region": [[x,y],...], "confidence": 0.99}, ...]
        ],
        "page_count": N,
        "model_version": "v6|v5|v4",
        "total_time": 1.23
    }
"""

import os
import sys
import json
import time
import glob
from pathlib import Path

# 性能优化：设置ONNX Runtime线程数
os.environ['OMP_NUM_THREADS'] = '4'
os.environ['ONNXRUNTIME_THREADS'] = '4'

# 完全离线模式
os.environ['HF_HUB_OFFLINE'] = '1'
os.environ['TRANSFORMERS_OFFLINE'] = '1'
os.environ['DISABLE_MODEL_SOURCE_CHECK'] = 'True'

# 获取脚本所在目录
SCRIPT_DIR = Path(__file__).parent.absolute()
PROJECT_ROOT = SCRIPT_DIR.parent

# 模型目录配置
DEFAULT_MODEL_DIR = PROJECT_ROOT / "models" / "rapidocr"
CUSTOM_MODEL_DIR = os.environ.get('RAPIDOCR_MODEL_DIR')
MODEL_DIR = Path(CUSTOM_MODEL_DIR) if CUSTOM_MODEL_DIR else DEFAULT_MODEL_DIR

# 模型版本配置：默认 v6，模型缺失时自动回退 v5 -> v4
SUPPORTED_VERSIONS = ("v6", "v5", "v4")
DEFAULT_VERSION = "v6"


def _normalize_version(raw):
    """校验强制版本配置，非法值告警后忽略（返回 None 走自动检测）。"""
    if raw is None:
        return None
    value = str(raw).strip().lower()
    if not value:
        return None
    if value in SUPPORTED_VERSIONS:
        return value
    print(f"[WARNING] RAPIDOCR_MODEL_VERSION={raw!r} 不合法，"
          f"可选值 {'/'.join(SUPPORTED_VERSIONS)}，已忽略并自动检测模型",
          file=sys.stderr)
    return None


FORCE_VERSION = _normalize_version(
    os.environ.get('RAPIDOCR_MODEL_VERSION') or os.environ.get('OCR_MODEL_VERSION'))
THREAD_NUM = int(os.environ.get('RAPIDOCR_THREAD_NUM', '4'))

# OCR引擎单例
_ocr_engine = None
_model_version = None


def _is_lfs_pointer(path):
    """Git LFS 指针文件不是真模型，视为文件缺失。"""
    try:
        if path.stat().st_size >= 1024:
            return False
        return b"git-lfs" in path.read_bytes()[:64]
    except OSError:
        return False


def _version_model_files(version):
    """某版本的检测+识别模型文件（回退判断只看这两件核心文件）。"""
    names = {
        "v6": ("ch_PP-OCRv6_medium_det_infer.onnx",
               "ch_PP-OCRv6_medium_rec_infer.onnx"),
        "v5": ("ch_PP-OCRv5_mobile_det_infer.onnx",
               "ch_PP-OCRv5_mobile_rec_infer.onnx"),
        "v4": ("ch_PP-OCRv4_det_infer.onnx",
               "ch_PP-OCRv4_rec_infer.onnx"),
    }[version]
    return [MODEL_DIR / name for name in names]


def _version_available(version):
    return all(f.exists() and not _is_lfs_pointer(f)
               for f in _version_model_files(version))


def detect_model_version():
    """
    自动检测模型版本
    优先检测V6，其次V5，最后使用V4
    配置指定的版本（包括应用默认传入的 v6）文件缺失时，
    告警并回退到实际存在的版本，而不是直接失败。
    """
    global _model_version

    if _model_version:
        return _model_version

    if FORCE_VERSION:
        if _version_available(FORCE_VERSION):
            _model_version = FORCE_VERSION
            return FORCE_VERSION
        print(f"[WARNING] 配置的模型版本 {FORCE_VERSION} 文件缺失或为 "
              f"LFS 指针，自动回退到实际存在的模型版本",
              file=sys.stderr)

    for version in SUPPORTED_VERSIONS:
        if _version_available(version):
            _model_version = version
            return version

    # 都不存在：返回配置版本（或默认 v4 路径），由 check_models 明确报错
    return FORCE_VERSION or "v4"


def get_model_paths(version=None):
    """
    获取模型路径
    
    Args:
        version: 'v4', 'v5' 或 'v6'，None则自动检测
        
    Returns:
        dict: 包含 det/rec/cls 模型路径的字典
    """
    if version is None:
        version = detect_model_version()
    
    if version == "v6":
        return {
            "det": MODEL_DIR / "ch_PP-OCRv6_medium_det_infer.onnx",
            "rec": MODEL_DIR / "ch_PP-OCRv6_medium_rec_infer.onnx",
            "cls": MODEL_DIR / "ch_ppocr_mobile_v2.0_cls_infer.onnx",
            # v6 ONNX 是否嵌入字典无法从仓库核实（LFS 指针），显式传字符集
            # ppocr_keys_v6.txt（18708 条，与 PP-OCRv6_medium_rec/inference.yml
            # 的 character_dict 一致），避免字典缺失导致识别乱码
            "dict": MODEL_DIR / "ppocr_keys_v6.txt",
        }
    elif version == "v5":
        return {
            "det": MODEL_DIR / "ch_PP-OCRv5_mobile_det_infer.onnx",
            "rec": MODEL_DIR / "ch_PP-OCRv5_mobile_rec_infer.onnx",
            "cls": MODEL_DIR / "ch_ppocr_mobile_v2.0_cls_infer.onnx",
            "dict": None,  # V5字典已嵌入模型
        }
    else:  # v4
        return {
            "det": MODEL_DIR / "ch_PP-OCRv4_det_infer.onnx",
            "rec": MODEL_DIR / "ch_PP-OCRv4_rec_infer.onnx",
            "cls": MODEL_DIR / "ch_ppocr_mobile_v2.0_cls_infer.onnx",
            "dict": MODEL_DIR / "ppocr_keys_v1.txt",
        }


def check_models():
    """检查模型文件是否存在"""
    version = detect_model_version()
    paths = get_model_paths(version)
    
    missing = []
    for key, path in paths.items():
        if path and not path.exists():
            missing.append(path.name)

    if missing:
        print(f"[ERROR] 缺少模型文件: {missing}", file=sys.stderr)
        print(f"[INFO] 模型目录: {MODEL_DIR}", file=sys.stderr)
        print("[INFO] 请确认 models/rapidocr 下模型完整（Git 仓库中为 LFS 文件，"
              "需 git lfs pull 拉取真实模型）", file=sys.stderr)
        return False

    # LFS 指针文件不是真模型，提前报错而不是初始化时才失败
    for key in ("det", "rec", "cls"):
        path = paths.get(key)
        if path and path.exists() and path.stat().st_size < 1024:
            try:
                head = path.read_bytes()[:64]
            except OSError:
                head = b""
            if b"git-lfs" in head:
                print(f"[ERROR] {path.name} 是 Git LFS 指针文件而非真实模型，"
                      "请先 git lfs pull 或放入完整模型文件", file=sys.stderr)
                return False
    
    return True


def get_ocr_engine():
    """获取或初始化OCR引擎（单例模式）"""
    global _ocr_engine
    
    if _ocr_engine is not None:
        return _ocr_engine
    
    try:
        from rapidocr_onnxruntime import RapidOCR
    except ImportError as e:
        print(f"[ERROR] 未安装 rapidocr_onnxruntime: {e}", file=sys.stderr)
        print("[INFO] 请运行: pip install rapidocr_onnxruntime", file=sys.stderr)
        sys.exit(2)
    
    version = detect_model_version()
    paths = get_model_paths(version)
    
    start_time = time.time()
    print(f"[PROGRESS] 正在初始化 RapidOCR {version.upper()}...", file=sys.stderr, flush=True)
    print(f"[INFO] 模型目录: {MODEL_DIR}", file=sys.stderr, flush=True)
    print(f"[INFO] 推理线程: {THREAD_NUM}", file=sys.stderr, flush=True)
    
    try:
        # 构建初始化参数
        init_params = {
            "det_model_path": str(paths["det"]),
            "rec_model_path": str(paths["rec"]),
            "cls_model_path": str(paths["cls"]) if paths["cls"].exists() else None,
            "thread_num": THREAD_NUM,
        }

        # v6/v4 显式传字符集文件；v5 字典由 convert_v5_to_onnx.py 嵌入
        # ONNX metadata，rapidocr_onnxruntime 会自动读取
        if paths["dict"] and paths["dict"].exists():
            init_params["rec_keys_path"] = str(paths["dict"])
            print(f"[INFO] 识别字典: {paths['dict']}", file=sys.stderr, flush=True)
        elif version in ("v6", "v4"):
            print(f"[WARNING] {version} 字典文件缺失: {paths['dict']}，"
                  "将尝试读取模型内嵌字典，识别可能乱码", file=sys.stderr, flush=True)

        _ocr_engine = RapidOCR(**init_params)
        
        elapsed = time.time() - start_time
        print(f"[PROGRESS] RapidOCR {version.upper()} 初始化完成，耗时 {elapsed:.1f} 秒", file=sys.stderr, flush=True)
        
    except Exception as e:
        print(f"[ERROR] OCR引擎初始化失败: {e}", file=sys.stderr)
        raise
    
    return _ocr_engine


def process_single_image(ocr_engine, img_path):
    """
    处理单张图片
    
    Returns:
        tuple: (page_items列表, 耗时秒数)
    """
    result, elapse = ocr_engine(img_path)
    
    page_items = []
    if result:
        for item in result:
            if len(item) >= 3:
                box, text, score = item[0], item[1], item[2]
                page_items.append({
                    "text": text,
                    "text_region": [[int(p[0]), int(p[1])] for p in box] if box else [],
                    "confidence": float(score) if isinstance(score, (int, float)) else None  # 无真实分数时如实给 null，不造假
                })
    
    # 确保 elapse 是数字（RapidOCR 可能返回列表）
    if isinstance(elapse, (list, tuple)):
        elapse = sum(elapse) if elapse else 0.0
    elif not isinstance(elapse, (int, float)):
        elapse = 0.0
    
    return page_items, float(elapse)


def process_images(inputs):
    """
    批量处理图片
    
    Args:
        inputs: 图片路径列表
        
    Returns:
        dict: 包含pages和统计信息的结果字典
    """
    ocr = get_ocr_engine()
    version = detect_model_version()
    total = len(inputs)
    
    print(f"[PROGRESS] 开始识别 {total} 张图片...", file=sys.stderr, flush=True)
    
    start_time = time.time()
    pages = []
    total_elapse = 0
    
    for idx, img_path in enumerate(inputs):
        print(f"[PROGRESS] 处理第 {idx + 1}/{total} 页: {Path(img_path).name}", file=sys.stderr, flush=True)
        
        try:
            if not Path(img_path).exists():
                print(f"[WARNING] 文件不存在: {img_path}", file=sys.stderr)
                pages.append([])
                continue
            
            page_items, elapse = process_single_image(ocr, img_path)
            pages.append(page_items)
            total_elapse += elapse
            
            print(f"[PROGRESS] 识别 {len(page_items)} 个文本块，耗时 {elapse:.2f}s", file=sys.stderr, flush=True)
            
        except Exception as e:
            print(f"[ERROR] 处理 {img_path} 失败: {e}", file=sys.stderr)
            pages.append([])
    
    total_time = time.time() - start_time
    
    print(f"[PROGRESS] OCR 识别完成，总耗时 {total_time:.1f} 秒", file=sys.stderr, flush=True)
    
    return {
        "pages": pages,
        "page_count": len(pages),
        "model_version": version,
        "total_time": round(total_time, 3),
        "avg_time_per_page": round(total_time / total, 3) if total > 0 else 0
    }


def test_mode():
    """测试模式"""
    print("[TEST] RapidOCR 测试模式", file=sys.stderr)
    
    # 检查模型
    if not check_models():
        return 1
    
    # 测试初始化
    try:
        version = detect_model_version()
        ocr = get_ocr_engine()
        print(f"[TEST] RapidOCR {version.upper()} 初始化成功！", file=sys.stderr)
        
        # 输出状态信息
        result = {
            "status": "ok",
            "model_version": version,
            "model_dir": str(MODEL_DIR),
            "thread_num": THREAD_NUM
        }
        print(json.dumps(result, ensure_ascii=False))
        return 0
        
    except Exception as e:
        print(f"[TEST] 失败: {e}", file=sys.stderr)
        return 2


def version_mode():
    """版本信息模式"""
    try:
        from rapidocr_onnxruntime import RapidOCR
        import rapidocr_onnxruntime
        version_info = {
            "rapidocr_version": getattr(rapidocr_onnxruntime, "__version__", "unknown"),
            "model_version": detect_model_version(),
            "default_model_version": DEFAULT_VERSION,
            "supported_model_versions": list(SUPPORTED_VERSIONS),
            "model_dir": str(MODEL_DIR),
            "rec_keys_path": str(get_model_paths()["dict"]) if get_model_paths()["dict"] else None,
            "thread_num": THREAD_NUM,
            "python_version": sys.version
        }
        print(json.dumps(version_info, ensure_ascii=False, indent=2))
    except ImportError:
        print("[ERROR] rapidocr_onnxruntime 未安装", file=sys.stderr)
        return 1
    return 0


def main():
    """主函数"""
    if len(sys.argv) < 2:
        print("Usage: python rapidocr_wrapper.py <img1> [img2] ...", file=sys.stderr)
        print("       python rapidocr_wrapper.py --test", file=sys.stderr)
        print("       python rapidocr_wrapper.py --version", file=sys.stderr)
        print("", file=sys.stderr)
        print("Environment Variables:", file=sys.stderr)
        print("       RAPIDOCR_MODEL_DIR: 模型目录", file=sys.stderr)
        print("       RAPIDOCR_MODEL_VERSION: v6（默认）/ v5 / v4", file=sys.stderr)
        print("       RAPIDOCR_THREAD_NUM: 推理线程数", file=sys.stderr)
        sys.exit(1)
    
    # 测试模式
    if sys.argv[1] == '--test':
        sys.exit(test_mode())
    
    # 版本模式
    if sys.argv[1] == '--version':
        sys.exit(version_mode())
    
    # 正常OCR模式
    inputs = sys.argv[1:]
    
    # 检查模型
    if not check_models():
        sys.exit(2)
    
    # 检查输入文件
    missing = [f for f in inputs if not Path(f).exists()]
    if missing:
        print(f"[ERROR] 文件不存在: {missing}", file=sys.stderr)
        sys.exit(2)
    
    try:
        result = process_images(inputs)
        print(json.dumps(result, ensure_ascii=False))
    except Exception as e:
        import traceback
        error_details = {
            "error": str(e),
            "traceback": traceback.format_exc()
        }
        print(json.dumps(error_details, ensure_ascii=False), file=sys.stderr)
        sys.exit(2)


if __name__ == '__main__':
    main()
