; PDFUtil NSIS 安装器自定义逻辑（electron-builder include）
; 依赖安装逻辑由原 Install.bat 迁移而来：
;   逐项检测，已装跳过；未装时从 resources\embedded 离线静默安装；
;   embedded/deploy-package 缺失或单项失败只记录日志并提示，不中断整体安装。
; 不修改系统 PATH：main.js 运行时按固定路径/相对 resources 查找依赖并拼装子进程 PATH。
; 卸载不移除 Java/Python/Ghostscript/LibreOffice/VC++ 等系统级共享软件。

!macro customHeader
  !include "LogicLib.nsh"
!ifndef BUILD_UNINSTALLER

  Var EmbeddedDir
  Var DeployDir
  Var DepsMissing
  Var PythonExe

  ; 安装日志：同时输出到安装详情页和 $INSTDIR\install-deps.log
  Function PdfUtilLog
    Exch $R0
    DetailPrint $R0
    ClearErrors
    FileOpen $R1 "$INSTDIR\install-deps.log" a
    ${IfNot} ${Errors}
      FileSeek $R1 0 END
      FileWrite $R1 "$R0$\r$\n"
      FileClose $R1
    ${EndIf}
    Pop $R0
  FunctionEnd

  ; 记录一项缺失/失败的依赖（不中断安装）
  Function PdfUtilMarkMissing
    Exch $R0
    Push "  [警告] $R0 未就绪，相关功能可能不可用"
    Call PdfUtilLog
    StrCpy $DepsMissing "$DepsMissing$R0；"
    Pop $R0
  FunctionEnd

  ; 在目录下查找第一个含指定子路径的前缀目录
  ; 入参（依次 Push）：目录、子路径、前缀通配；出参：$R5（空表示未找到）
  Function PdfUtilFindSubDir
    Pop $R4
    Pop $R3
    Pop $R2
    StrCpy $R5 ""
    FindFirst $R0 $R1 "$R2\$R4"
    ${DoWhile} $R1 != ""
      ${If} $R1 != "."
      ${AndIf} $R1 != ".."
        IfFileExists "$R2\$R1\$R3" 0 +3
          StrCpy $R5 "$R2\$R1\$R3"
          ${ExitDo}
      ${EndIf}
      FindNext $R0 $R1
    ${Loop}
    FindClose $R0
  FunctionEnd

  ; 用 PowerShell Expand-Archive 解压 zip：依次 Push zip路径、目标目录
  Function PdfUtilExpandZip
    Pop $R3
    Pop $R2
    Push "  正在解压 $R2 ..."
    Call PdfUtilLog
    CreateDirectory "$R3"
    ExecWait '"$WINDIR\System32\WindowsPowerShell\v1.0\powershell.exe" -NoProfile -ExecutionPolicy Bypass -Command "Expand-Archive -LiteralPath $\'$R2$\' -DestinationPath $\'$R3$\' -Force"' $0
  FunctionEnd

  Function PdfUtilInstallVCRuntime
    Push "[依赖 1/7] 检查 Visual C++ Runtime..."
    Call PdfUtilLog
    ReadRegDWORD $0 HKLM "SOFTWARE\Microsoft\VisualStudio\14.0\VC\Runtimes\x64" "Installed"
    ${If} $0 == 1
      Push "  [OK] Visual C++ Runtime 已安装"
      Call PdfUtilLog
      Return
    ${EndIf}
    IfFileExists "$EmbeddedDir\06_VC_redist.x64.exe" 0 vcMissing
      Push "  正在静默安装 Visual C++ Runtime..."
      Call PdfUtilLog
      ExecWait '"$EmbeddedDir\06_VC_redist.x64.exe" /install /quiet /norestart' $0
      ${If} $0 == 0
      ${OrIf} $0 == 3010
      ${OrIf} $0 == 1638
        Push "  [OK] Visual C++ Runtime 安装完成（退出码 $0）"
        Call PdfUtilLog
      ${Else}
        Push "Visual C++ Runtime（安装退出码 $0）"
        Call PdfUtilMarkMissing
      ${EndIf}
      Return
    vcMissing:
    Push "Visual C++ Runtime（离线包缺失）"
    Call PdfUtilMarkMissing
  FunctionEnd

  Function PdfUtilFindJava
    ; 返回 $R5：java.exe 完整路径，空表示未找到
    StrCpy $R5 ""
    IfFileExists "$EmbeddedDir\jre\bin\java.exe" 0 +3
      StrCpy $R5 "$EmbeddedDir\jre\bin\java.exe"
      Return
    Push "$EmbeddedDir"
    Push "bin\java.exe"
    Push "jdk-*"
    Call PdfUtilFindSubDir
    ${If} $R5 != ""
      Return
    ${EndIf}
    ReadEnvStr $0 "JAVA_HOME"
    ${If} $0 != ""
      IfFileExists "$0\bin\java.exe" 0 +3
        StrCpy $R5 "$0\bin\java.exe"
        Return
    ${EndIf}
    IfFileExists "$PROGRAMFILES64\Java\jdk-11\bin\java.exe" 0 +3
      StrCpy $R5 "$PROGRAMFILES64\Java\jdk-11\bin\java.exe"
      Return
    Push "$PROGRAMFILES64\Eclipse Adoptium"
    Push "bin\java.exe"
    Push "jdk-11*"
    Call PdfUtilFindSubDir
    ${If} $R5 != ""
      Return
    ${EndIf}
    ; 兼容旧 bat 安装位置
    Push "$PROGRAMFILES64\PDFUtil"
    Push "bin\java.exe"
    Push "jdk-*"
    Call PdfUtilFindSubDir
  FunctionEnd

  Function PdfUtilInstallJava
    Push "[依赖 2/7] 检查 Java 11..."
    Call PdfUtilLog
    Call PdfUtilFindJava
    ${If} $R5 != ""
      Push "  [OK] 已找到 Java：$R5"
      Call PdfUtilLog
      Return
    ${EndIf}
    IfFileExists "$EmbeddedDir\01_jdk-11.0.30.7-hotspot.zip" 0 javaMissing
      Push "$EmbeddedDir\01_jdk-11.0.30.7-hotspot.zip"
      Push "$EmbeddedDir"
      Call PdfUtilExpandZip
      Call PdfUtilFindJava
      ${If} $R5 != ""
        Push "  [OK] Java 已解压到 $R5"
        Call PdfUtilLog
      ${Else}
        Push "Java 11（解压后未找到 java.exe）"
        Call PdfUtilMarkMissing
      ${EndIf}
      Return
    javaMissing:
    Push "Java 11（离线包缺失）"
    Call PdfUtilMarkMissing
  FunctionEnd

  Function PdfUtilFindPython
    StrCpy $PythonExe ""
    IfFileExists "$PROGRAMFILES64\Python310\python.exe" 0 +3
      StrCpy $PythonExe "$PROGRAMFILES64\Python310\python.exe"
      Return
    IfFileExists "$LOCALAPPDATA\Programs\Python\Python310\python.exe" 0 +3
      StrCpy $PythonExe "$LOCALAPPDATA\Programs\Python\Python310\python.exe"
      Return
    IfFileExists "C:\Python310\python.exe" 0 +2
      StrCpy $PythonExe "C:\Python310\python.exe"
  FunctionEnd

  Function PdfUtilInstallPython
    Push "[依赖 3/7] 检查 Python 3.10..."
    Call PdfUtilLog
    Call PdfUtilFindPython
    ${If} $PythonExe != ""
      Push "  [OK] 已找到 Python：$PythonExe"
      Call PdfUtilLog
      Return
    ${EndIf}
    IfFileExists "$EmbeddedDir\02_python-3.10.9-amd64.exe" 0 pythonMissing
      Push "  正在静默安装 Python 3.10（不改系统 PATH）..."
      Call PdfUtilLog
      ExecWait '"$EmbeddedDir\02_python-3.10.9-amd64.exe" /quiet InstallAllUsers=1 Include_pip=1 Include_test=0 PrependPath=0' $0
      Call PdfUtilFindPython
      ${If} $PythonExe != ""
        Push "  [OK] Python 已安装：$PythonExe"
        Call PdfUtilLog
      ${Else}
        Push "Python 3.10（安装退出码 $0）"
        Call PdfUtilMarkMissing
      ${EndIf}
      Return
    pythonMissing:
    Push "Python 3.10（离线包缺失）"
    Call PdfUtilMarkMissing
  FunctionEnd

  Function PdfUtilInstallGhostscript
    Push "[依赖 4/7] 检查 Ghostscript..."
    Call PdfUtilLog
    Push "$PROGRAMFILES64\gs"
    Push "bin\gswin64c.exe"
    Push "gs*"
    Call PdfUtilFindSubDir
    ${If} $R5 != ""
      Push "  [OK] 已找到 Ghostscript：$R5"
      Call PdfUtilLog
      Return
    ${EndIf}
    IfFileExists "$EmbeddedDir\03_gs10060w64.exe" 0 gsMissing
      Push "  正在静默安装 Ghostscript..."
      Call PdfUtilLog
      ExecWait '"$EmbeddedDir\03_gs10060w64.exe" /S' $0
      Push "$PROGRAMFILES64\gs"
      Push "bin\gswin64c.exe"
      Push "gs*"
      Call PdfUtilFindSubDir
      ${If} $R5 != ""
        Push "  [OK] Ghostscript 已安装：$R5"
        Call PdfUtilLog
      ${Else}
        Push "Ghostscript（安装退出码 $0）"
        Call PdfUtilMarkMissing
      ${EndIf}
      Return
    gsMissing:
    Push "Ghostscript（离线包缺失）"
    Call PdfUtilMarkMissing
  FunctionEnd

  Function PdfUtilFindPoppler
    Push "$EmbeddedDir"
    Push "Library\bin\pdftoppm.exe"
    Push "poppler-*"
    Call PdfUtilFindSubDir
    ${If} $R5 != ""
      Return
    ${EndIf}
    ; 兼容旧 bat 安装位置
    Push "$PROGRAMFILES64\PDFUtil"
    Push "Library\bin\pdftoppm.exe"
    Push "poppler-*"
    Call PdfUtilFindSubDir
  FunctionEnd

  Function PdfUtilInstallPoppler
    Push "[依赖 5/7] 检查 Poppler..."
    Call PdfUtilLog
    Call PdfUtilFindPoppler
    ${If} $R5 != ""
      Push "  [OK] 已找到 Poppler：$R5"
      Call PdfUtilLog
      Return
    ${EndIf}
    IfFileExists "$EmbeddedDir\04_Release-25.12.0-0.zip" 0 popplerMissing
      Push "$EmbeddedDir\04_Release-25.12.0-0.zip"
      Push "$EmbeddedDir"
      Call PdfUtilExpandZip
      Call PdfUtilFindPoppler
      ${If} $R5 != ""
        Push "  [OK] Poppler 已解压到 $R5"
        Call PdfUtilLog
      ${Else}
        Push "Poppler（解压后未找到 pdftoppm.exe）"
        Call PdfUtilMarkMissing
      ${EndIf}
      Return
    popplerMissing:
    Push "Poppler（离线包缺失）"
    Call PdfUtilMarkMissing
  FunctionEnd

  Function PdfUtilInstallLibreOffice
    Push "[依赖 6/7] 检查 LibreOffice..."
    Call PdfUtilLog
    IfFileExists "$PROGRAMFILES64\LibreOffice\program\soffice.exe" 0 loInstall
      Push "  [OK] 已找到 LibreOffice"
      Call PdfUtilLog
      Return
    loInstall:
    IfFileExists "$EmbeddedDir\05_LibreOffice_26.2.1_Win_x86-64.msi" 0 loMissing
      Push "  正在静默安装 LibreOffice（耗时较长）..."
      Call PdfUtilLog
      ExecWait '"$SYSDIR\msiexec.exe" /i "$EmbeddedDir\05_LibreOffice_26.2.1_Win_x86-64.msi" /qn /norestart' $0
      ${If} $0 == 0
      ${OrIf} $0 == 3010
        Push "  [OK] LibreOffice 安装完成（退出码 $0）"
        Call PdfUtilLog
      ${Else}
        Push "LibreOffice（安装退出码 $0）"
        Call PdfUtilMarkMissing
      ${EndIf}
      Return
    loMissing:
    Push "LibreOffice（离线包缺失）"
    Call PdfUtilMarkMissing
  FunctionEnd

  Function PdfUtilInstallPythonDeps
    Push "[依赖 7/7] 检查 Python 依赖（RapidOCR 等）..."
    Call PdfUtilLog
    Call PdfUtilFindPython
    ${If} $PythonExe == ""
      Push "Python 依赖（无可用 Python）"
      Call PdfUtilMarkMissing
      Return
    ${EndIf}
    ExecWait '"$PythonExe" -c "import rapidocr_onnxruntime"' $0
    ${If} $0 == 0
      Push "  [OK] RapidOCR 已安装"
      Call PdfUtilLog
      Return
    ${EndIf}
    IfFileExists "$DeployDir\*.whl" 0 depsMissing
      Push "  正在从离线包安装 Python 依赖（$DeployDir）..."
      Call PdfUtilLog
      ExecWait '"$PythonExe" -m pip install --no-index --find-links="$DeployDir" --disable-pip-version-check --quiet numpy Pillow opencv-python onnxruntime' $0
      Push "  基础依赖安装退出码 $0"
      Call PdfUtilLog
      ExecWait '"$PythonExe" -m pip install --no-index --find-links="$DeployDir" --disable-pip-version-check rapidocr-onnxruntime' $0
      Push "  RapidOCR 安装退出码 $0"
      Call PdfUtilLog
      ExecWait '"$PythonExe" -m pip install --no-index --find-links="$DeployDir" --disable-pip-version-check --quiet pdf2image pymupdf shapely pyclipper PyYAML tqdm' $0
      Push "  PDF 依赖安装退出码 $0"
      Call PdfUtilLog
      ExecWait '"$PythonExe" -c "import rapidocr_onnxruntime"' $0
      ${If} $0 == 0
        Push "  [OK] Python 依赖安装完成"
        Call PdfUtilLog
      ${Else}
        Push "Python 依赖（RapidOCR 导入验证失败）"
        Call PdfUtilMarkMissing
      ${EndIf}
      Return
    depsMissing:
    Push "Python 依赖（deploy-package 离线包缺失）"
    Call PdfUtilMarkMissing
  FunctionEnd
!endif
!macroend

!macro customInstall
  StrCpy $EmbeddedDir "$INSTDIR\resources\embedded"
  StrCpy $DeployDir "$INSTDIR\resources\deploy-package"
  StrCpy $DepsMissing ""

  ; 创建数据目录
  CreateDirectory "$APPDATA\pdfutil"
  CreateDirectory "$APPDATA\pdfutil\data"
  CreateDirectory "$APPDATA\pdfutil\upload"
  CreateDirectory "$APPDATA\pdfutil\output"
  CreateDirectory "$APPDATA\pdfutil\logs"

  ; 写入配置文件路径
  FileOpen $0 "$APPDATA\pdfutil\paths.ini" w
  FileWrite $0 "[Paths]$\r$\n"
  FileWrite $0 "ModelsDir=$INSTDIR\resources\models$\r$\n"
  FileWrite $0 "ScriptsDir=$INSTDIR\resources\scripts$\r$\n"
  FileWrite $0 "JarPath=$INSTDIR\resources\pdfutil-admin.jar$\r$\n"
  FileClose $0

  ; 依赖安装（原 Install.bat 逻辑）：单项失败不中断整体安装
  Push "开始检查/安装运行依赖，日志：$INSTDIR\install-deps.log"
  Call PdfUtilLog
  Call PdfUtilInstallVCRuntime
  Call PdfUtilInstallJava
  Call PdfUtilInstallPython
  Call PdfUtilInstallGhostscript
  Call PdfUtilInstallPoppler
  Call PdfUtilInstallLibreOffice
  Call PdfUtilInstallPythonDeps

  ${If} $DepsMissing != ""
    Push "依赖检查完成，以下未就绪：$DepsMissing"
    Call PdfUtilLog
    ${IfNot} ${Silent}
      MessageBox MB_ICONEXCLAMATION "应用已安装，但以下依赖未就绪，相关功能可能不可用：$\r$\n$\r$\n$DepsMissing$\r$\n$\r$\n请查看日志 $INSTDIR\install-deps.log，或补齐离线依赖包后重新运行安装程序。"
    ${EndIf}
  ${Else}
    Push "全部依赖就绪。"
    Call PdfUtilLog
  ${EndIf}
!macroend

!macro customUnInstall
  ; 只停止本应用进程；Java 只停命令行含 pdfutil-admin.jar 的后端，不动其他 Java 程序
  DetailPrint "正在停止格式转换工具进程..."
  ExecWait '"$SYSDIR\taskkill.exe" /IM "PDF-APP.exe" /F' $0
  ExecWait `"$WINDIR\System32\WindowsPowerShell\v1.0\powershell.exe" -NoProfile -ExecutionPolicy Bypass -Command "Get-CimInstance Win32_Process | Where-Object { $$_.Name -eq 'java.exe' -and $$_.CommandLine -like '*pdfutil-admin.jar*' } | ForEach-Object { Stop-Process -Id $$_.ProcessId -Force -ErrorAction SilentlyContinue }"` $0

  ; 清理旧 bat 安装遗留的快捷方式（新安装器的快捷方式由 electron-builder 删除）
  Delete "$DESKTOP\PDFUtil.lnk"
  RMDir /r "$SMPROGRAMS\PDFUtil"

  ; 本安装器不修改系统 PATH；仅清理旧 Install.bat 写入的 PDFUtil 相关项
  DetailPrint "正在清理旧版遗留的 PATH 项..."
  ExecWait `"$WINDIR\System32\WindowsPowerShell\v1.0\powershell.exe" -NoProfile -ExecutionPolicy Bypass -Command "$$k='HKLM:\SYSTEM\CurrentControlSet\Control\Session Manager\Environment'; $$p=(Get-ItemProperty -Path $$k).Path; $$n=(($$p -split ';') | Where-Object { $$_ -and $$_ -notlike '*\Program Files\PDFUtil\*' }) -join ';'; if ($$n -ne $$p) { Set-ItemProperty -Path $$k -Name Path -Value $$n }"` $0

  DetailPrint "Java、Python、Ghostscript、LibreOffice、VC++ 运行库为系统共享软件，不会被卸载；如需移除请通过 Windows 设置操作。"

  ; 询问是否保留用户数据；静默卸载默认保留
  ${IfNot} ${Silent}
    MessageBox MB_YESNO|MB_ICONQUESTION "是否保留应用数据（转换记录、输出文件等）？$\r$\n$\r$\n选择“否”将删除 $APPDATA\pdfutil 与 $APPDATA\pdfutil-desktop。" IDYES pdfutilKeepData
    RMDir /r "$APPDATA\pdfutil"
    RMDir /r "$APPDATA\pdfutil-desktop"
    pdfutilKeepData:
  ${EndIf}
!macroend
