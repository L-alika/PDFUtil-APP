# PDF 工具箱

`POST /api/pdf/toolbox/execute`，批量套同一操作，逐文件报告，单文件失败不中断。输出新文件不覆盖源文件（后缀区分，重名加序号）。密码不落盘不记日志。接口受 LocalAccessInterceptor 保护。

| operation | 说明 | 主要参数 |
|---|---|---|
| compress | 图片按目标 DPI 重采样 + JPEG 重编码，只替换图片 XObject，双层 PDF 文本层保留 | targetDpi(150)、jpegQuality(0.75) |
| encrypt | AES-128 加密 | userPassword、ownerPassword、allowPrint/Copy/Modify |
| decrypt | 解密 | password（原密码） |
| watermark | 文字水印居中/平铺 | watermarkText、FontSize、Color、Opacity、Angle、Tile |
| pagenumber | 页码 | pageNumberPosition、Start、Format（{X}/{Y}） |
| bookmarks | 加书签/按文件名/删全部/保留已有 | bookmarks[{title,page}]、bookmarksFromFilename、clearBookmarks、keepExistingBookmarks |
| rotate | 旋转 | pages（空=全部）、rotateDegrees（90 倍数） |
| delete-pages | 删除页 | pages 如 1,3,5-8 |
| extract-pages | 提取页 | pages |
| reorder | 调整顺序，未列出页追加末尾不丢页 | pages 如 3,1,2,4- |

输入：files 路径列表和/或 inputDir 目录递归收集；outputDir 空则源同目录。加密 PDF 操作需 password。
