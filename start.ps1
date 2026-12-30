[CmdletBinding()] # 启用标准脚本错误处理与帮助约定。
param([switch]$UseDocker, [switch]$Stop, [switch]$InstallDependencies, [string]$EnvFile = '.env', [string]$VaultPath = '', [string]$RuntimePath = '', [switch]$DesktopMode, [switch]$SkipBuild) # 默认本地启动；可明确选择独立配置、正文和运行目录。
Set-StrictMode -Version Latest # 提前暴露缺失字段与未初始化变量。
$ErrorActionPreference = 'Stop' # 任何关键步骤失败立即停止启动流程。
$projectRoot = $PSScriptRoot # 始终以脚本所在仓库根目录定位文件。
$scriptStartedMs = [DateTimeOffset]::UtcNow.ToUnixTimeMilliseconds() # 脚本开始执行的 UTC 毫秒时间戳，用于启动耗时分析。
$timingEnabled = $false # 仅本地启动流程启用阶段计时，停止与容器模式不记录。
$timingMarks = [ordered]@{} # 按执行顺序保存各阶段时间戳。
function Set-TimingMark([string]$Name) { # 记录一个启动阶段的时间戳并增量落盘，供启动页实时显示真实耗时。
    if ($script:timingEnabled) { $script:timingMarks[$Name] = [DateTimeOffset]::UtcNow.ToUnixTimeMilliseconds(); Save-TimingRecord 'running' }
} # 结束阶段计时。
function Save-TimingRecord([string]$Outcome) { # 将各阶段耗时写入运行日志，写入失败不影响启动流程。
    if (-not $script:timingEnabled) { return }
    try {
        $logDirectory = Join-Path $runtimeRoot 'logs'
        $null = New-Item -ItemType Directory -Path $logDirectory -Force
        $started = [long]$script:timingMarks['scriptStart']
        $finished = [DateTimeOffset]::UtcNow.ToUnixTimeMilliseconds()
        $marks = @()
        foreach ($name in $script:timingMarks.Keys) { $marks += [ordered]@{ name = $name; at = [long]$script:timingMarks[$name]; offsetMs = ([long]$script:timingMarks[$name] - $started) } }
        $record = [ordered]@{ version = 1; outcome = $Outcome; script = [ordered]@{ startedAt = $started; finishedAt = $finished; durationMs = ($finished - $started); marks = $marks } }
        $target = Join-Path $logDirectory 'startup-timing.json'
        $temp = $target + '.tmp'
        [IO.File]::WriteAllText($temp, ($record | ConvertTo-Json -Depth 6), [Text.UTF8Encoding]::new($false))
        Move-Item -LiteralPath $temp -Destination $target -Force
    } catch { } # 计时记录失败不能影响服务启动。
} # 结束阶段计时保存。
function Resolve-ProjectPath([string]$Value) { # 相对路径统一相对于项目根目录，避免调用位置改变含义。
    if (-not [IO.Path]::IsPathRooted($Value)) { $Value = Join-Path $projectRoot $Value } # 不依赖当前终端目录。
    $full = [IO.Path]::GetFullPath($Value); $root = [IO.Path]::GetPathRoot($full) # 保留磁盘根或共享根末尾的分隔符。
    if ($full -eq $root) { return $root } else { return $full.TrimEnd([IO.Path]::DirectorySeparatorChar) } # 使用规范绝对路径核验状态与挂载。
} # 结束项目路径解析。
$envPath = Resolve-ProjectPath $EnvFile # 配置路径仅用于启动，本地停止不读取配置，始终相对于代码根。
$appHome = $projectRoot; $vaultRoot = ''; $runtimeRoot = ''; $statePath = '' # 应用数据根在加载环境后解析，代码根始终不变。
$pythonExecutables = @() # 允许的解释器路径在本地启动或停止时从虚拟环境配置读取。
$jarPath = Join-Path $projectRoot 'gateway/target/gateway-0.0.1-SNAPSHOT.jar' # 固定可执行网关产物路径。
$venvPython = Join-Path $projectRoot '.venv/Scripts/python.exe' # Windows 项目虚拟环境解释器。
$servicePython = $venvPython # 服务实际使用的解释器，优先选择不受目录完整性限制的基础解释器。
$servicePythonWindowless = $venvPython # 无控制台入口默认回退到标准解释器，Windows 专用 pythonw 在下方解析。
$venvConfigPath = Join-Path $projectRoot '.venv/pyvenv.cfg' # 只读取标准虚拟环境元数据，不执行文件内容。
if (Test-Path -LiteralPath $venvConfigPath -PathType Leaf) { # 已创建虚拟环境时才有基础解释器记录。
    foreach ($venvLine in [IO.File]::ReadAllLines($venvConfigPath)) { # 逐行识别标准字段。
        if ($venvLine -match '^executable\s*=\s*(.+)$') { # 仅接受解释器路径字段。
            $venvBasePython = $Matches[1].Trim() # 基础解释器通常是普通目录中的完整安装。
            if (-not [string]::IsNullOrWhiteSpace($venvBasePython) -and (Test-Path -LiteralPath $venvBasePython -PathType Leaf)) { $servicePython = $venvBasePython } # 基础解释器避免继承 .venv 目录的完整性标签。
            break # 第一个标准字段即可确定解释器。
        }
    }
}
$windowlessPython = Join-Path (Split-Path -Parent $servicePython) 'pythonw.exe' # pythonw 与基础解释器同目录且不创建控制台窗口。
if (Test-Path -LiteralPath $windowlessPython -PathType Leaf) { $servicePythonWindowless = $windowlessPython } # 只有实际存在的无控制台入口才替换默认解释器。
$savedEnvironment = @{} # 保存被脚本修改的调用者环境以便恢复。
$started = [System.Collections.Generic.List[object]]::new() # 失败时只回收本次创建的进程对象。
$gatewayPort = 1008 # 外部桌面默认端口统一为1008，内部Python仍使用8000。
function Resolve-GatewayPort { # 只接收实际可监听且不冲突内部服务的整数端口。
    $value = if ([string]::IsNullOrWhiteSpace($env:AICE_GATEWAY_PORT)) { '1008' } else { $env:AICE_GATEWAY_PORT } # 兼容未配置的新版本默认值。
    if ($value -notmatch '^\d{1,5}$' -or [int]$value -lt 1 -or [int]$value -gt 65535 -or [int]$value -eq 8000) { throw '服务端口必须为1到65535的整数，且不能占用内部8000端口。' } # 明确拒绝歧义输入。
    $script:gatewayPort = [int]$value # 所有检查、进程参数与健康地址共享同一值。
} # 结束网关端口校验。
function Set-ChildEnvironment([string]$Name, [string]$Value) { # 所有环境写入统一经过可恢复入口。
    if (-not $savedEnvironment.ContainsKey($Name)) { $savedEnvironment[$Name] = [Environment]::GetEnvironmentVariable($Name, 'Process') } # 第一次修改时保留原值。
    [Environment]::SetEnvironmentVariable($Name, $Value, 'Process') # 仅当前脚本和随后启动的子进程可见。
} # 结束环境写入函数。
function Test-AbsolutePath([string]$Value) { # Windows 盘符相对路径与当前盘根路径都不算显式绝对路径。
    return ($Value -match '^[A-Za-z]:[\\/]' -or $Value -match '^\\\\[^\\/]+[\\/][^\\/]+(?:[\\/]|$)') # 接受完整盘符路径或包含共享名的网络绝对路径。
} # 结束绝对路径判定。
function Resolve-AppPath([string]$Value) { # 本地数据路径统一相对于应用数据根。
    if (-not (Test-AbsolutePath $Value)) { # 普通相对路径允许，含盘符或根分隔符的歧义路径拒绝。
        if ([IO.Path]::IsPathRooted($Value) -or $Value -match '^[A-Za-z]:') { throw '数据路径必须为普通相对路径或完整绝对路径。' } # 不依赖调用者当前磁盘目录。
        $Value = Join-Path $appHome $Value # 相对数据路径不再跟随代码根。
    } # 结束相对路径处理。
    return Resolve-ProjectPath $Value # 仅复用规范化逻辑，传入路径此时已为绝对路径。
} # 结束应用数据路径解析。
function Test-PathWithin([string]$Path, [string]$Parent) { # 边界检查不要求目标目录已经存在。
    $prefix = $Parent.TrimEnd([IO.Path]::DirectorySeparatorChar) + [IO.Path]::DirectorySeparatorChar # 使用分隔符防止同名前缀误判。
    return ([string]::Equals($Path, $Parent, [StringComparison]::OrdinalIgnoreCase) -or $Path.StartsWith($prefix, [StringComparison]::OrdinalIgnoreCase)) # Windows 路径忽略大小写比较。
} # 结束目录边界判定。
function Assert-AppPath([string]$Path, [string]$Name) { # 本地运行数据不得逃出应用数据根。
    if (-not (Test-PathWithin $Path $appHome)) { throw "$Name 必须位于 AICE_HOME 应用数据根目录内；请人工复制旧数据后修改配置，脚本不会迁移或删除数据。" } # 明确拒绝已有外路径配置。
    $current = $Path # 检查已有祖先，避免目录链接把运行写入重定向到根外。
    while ($current -and -not [string]::Equals($current, $appHome, [StringComparison]::OrdinalIgnoreCase)) { # 不要求尚未创建的目标路径存在。
        if (Test-Path -LiteralPath $current) { # 只有已经存在的节点需要链接检查。
            $item = Get-Item -LiteralPath $current -Force # 仅读取路径属性，不创建目录。
            if (($item.Attributes -band [IO.FileAttributes]::ReparsePoint) -ne 0) { throw "$Name 路径包含目录链接或重解析点；请使用应用数据根内的普通目录。" } # 保守拒绝可能逃逸的链接。
        } # 结束已有节点检查。
        $current = Split-Path -Path $current -Parent # 逐级向应用数据根回溯。
    } # 结束已有祖先检查。
} # 结束应用数据边界检查。
function Initialize-LocalPaths { # 启动在环境加载后调用，停止只使用当前进程环境。
    if (-not [string]::IsNullOrWhiteSpace($env:AICE_HOME)) { # 显式配置必须独立于调用位置。
        if (-not (Test-AbsolutePath $env:AICE_HOME)) { throw 'AICE_HOME 必须为显式绝对路径。' } # 不接受相对路径或仅有盘符的路径。
        $script:appHome = Resolve-ProjectPath $env:AICE_HOME # 规范化用户指定的数据根。
    } else { $script:appHome = $projectRoot } # 未配置时直接使用代码项目根。
    $script:runtimeRoot = Resolve-AppPath $(if ($RuntimePath) { $RuntimePath } else { 'runtime' }) # 运行参数相对应用根解析。
    $script:statePath = Join-Path $runtimeRoot 'run.json' # 记录本脚本创建的实际进程及启动器。
    if ($Stop) { # 停止允许显式绝对运行路径定位旧记录，不读配置或创建目录。
        if (-not ($RuntimePath -and (Test-AbsolutePath $RuntimePath))) { Assert-AppPath $runtimeRoot 'RuntimePath' } # 相对停止参数仍不得逃出当前应用根。
        return # 停止不解析正文和模型等无关配置。
    } # 结束停止路径定位。
    $script:vaultRoot = Resolve-AppPath $(if ($VaultPath) { $VaultPath } elseif ($env:AICE_VAULT_PATH) { $env:AICE_VAULT_PATH } else { 'memory-vault' }) # 命令行参数优先于最终环境值。
    Assert-AppPath $vaultRoot 'VaultPath'; Assert-AppPath $runtimeRoot 'RuntimePath' # 启动前拒绝根外正文和运行目录。
    if (Test-PathWithin $runtimeRoot $vaultRoot) { throw '运行目录不得位于正文目录内部。' } # 不向正文树写入运行数据。
    foreach ($name in @('AICE_DB_PATH', 'AICE_INDEX_PATH', 'AICE_VECTOR_PATH', 'AICE_EMBED_CACHE', 'FASTEMBED_CACHE_PATH', 'HF_HOME')) { # 已有外路径配置必须报错，不能静默覆盖。
        $value = [Environment]::GetEnvironmentVariable($name, 'Process') # 仅查看最终生效的配置值。
        if (-not [string]::IsNullOrWhiteSpace($value)) { Assert-AppPath (Resolve-AppPath $value) $name } # 允许根内旧值，实际写入仍由运行目录统一管理。
    } # 结束历史数据路径配置检查。
    if ($env:AICE_EMBED_MODEL_PATH) { # 显式离线模型也限定在应用数据根内。
        $modelPath = Resolve-AppPath $env:AICE_EMBED_MODEL_PATH # 相对模型路径以应用数据根为准。
        Assert-AppPath $modelPath 'AICE_EMBED_MODEL_PATH' # 外部模型不被静默接受。
        if (-not (Test-Path -LiteralPath $modelPath -PathType Container)) { throw '离线模型路径必须为现有目录。' } # 不要求运行与正文目录存在，但模型必须可读。
        Set-ChildEnvironment 'AICE_EMBED_MODEL_PATH' $modelPath # 子进程接收规范绝对模型目录。
    } # 结束模型目录校验。
    Set-ChildEnvironment 'AICE_HOME' $appHome # 向后端子服务及后续桌面子进程传递同一应用数据根。
} # 结束本地路径初始化。
function Initialize-LocalEnvironment { # 在任何本地依赖创建、安装或打包前设置运行临时环境。
    foreach ($folder in @('gateway', 'gateway/app.db', 'index', 'index/fts.db', 'index/chroma', 'index/embeddings.db', 'model-cache', 'model-cache/fastembed', 'model-cache/huggingface', 'logs', 'tmp', 'tmp/java', 'python-cache', 'java-cds')) { Assert-AppPath (Join-Path $runtimeRoot $folder) '运行数据路径' } # 创建之前拒绝已有数据子路径中的链接逃逸。
    foreach ($folder in @('gateway', 'index', 'model-cache', 'logs', 'tmp', 'tmp/java', 'python-cache', 'java-cds')) { $null = New-Item -ItemType Directory -Path (Join-Path $runtimeRoot $folder) -Force } # 提前创建应用专属运行目录。
    foreach ($name in @('TEMP', 'TMP', 'TMPDIR')) { Set-ChildEnvironment $name (Join-Path $runtimeRoot 'tmp') } # 所有子进程共享应用运行临时目录。
    Set-ChildEnvironment 'PYTHONPYCACHEPREFIX' (Join-Path $runtimeRoot 'python-cache') # 阻止基础解释器库目录写入字节码。
    Set-ChildEnvironment 'PYTHONPATH' (Join-Path $projectRoot '.venv/Lib/site-packages') # 基础解释器仍从项目虚拟环境加载依赖，避免虚拟环境目录的完整性标签限制。
    Set-ChildEnvironment 'PYTHONNOUSERSITE' '1' # 子进程不加载用户级包目录。
    Set-ChildEnvironment 'FASTEMBED_CACHE_PATH' (Join-Path $runtimeRoot 'model-cache/fastembed') # 模型缓存始终属于应用运行目录。
    Set-ChildEnvironment 'HF_HOME' (Join-Path $runtimeRoot 'model-cache/huggingface') # 下载缓存与用户全局目录隔离。
} # 结束本地临时环境初始化。
function Import-LocalEnvironment { # 只解析受限键值语法，绝不执行环境文件内容。
    if (-not (Test-Path -LiteralPath $envPath -PathType Leaf)) { throw '缺少 .env；请复制 .env.example 为 .env，替换三个凭证占位值后重试。' } # 不自动生成或打印密钥。
    $seen = @{} # 重复键拒绝处理，避免与 Compose 的覆盖顺序发生分歧。
    foreach ($line in [IO.File]::ReadAllLines($envPath, [Text.Encoding]::UTF8)) { # 按明确编码逐行处理。
        if ([string]::IsNullOrWhiteSpace($line) -or $line.TrimStart().StartsWith('#')) { continue } # 忽略空行及整行注释。
        if ($line -notmatch '^\s*(AICE_[A-Z0-9_]+|FASTEMBED_CACHE_PATH|HF_HOME)\s*=\s*(.*)$') { throw '环境文件存在不支持的键值语法；请按模板填写。' } # 拒绝任意脚本、导出语法和多行值。
        $name = $Matches[1]; $raw = $Matches[2].Trim() # 只提取变量名与待验证的字面值。
        if ($seen.ContainsKey($name)) { throw "环境文件存在重复键 $name。" } # 只输出键名，不回显敏感值。
        $seen[$name] = $true # 环境优先规则不影响文件内部重复检查。
        if ($raw.StartsWith('#')) { $value = '' } elseif ($raw.StartsWith("'")) { # 等号后直接注释表示空值，单引号内部原样保留 JSON 与特殊字符。
            if ($raw -notmatch "^'([^']*)'\s*(?:#.*)?$") { throw '环境文件单引号值不完整。' } # 不允许引号后出现可执行内容。
            $value = $Matches[1] # 不做变量替换或反斜杠展开。
        } elseif ($raw.StartsWith('"')) { # 双引号同样按字面值解析，不执行插值。
            if ($raw -notmatch '^"([^"]*)"\s*(?:#.*)?$') { throw '环境文件双引号值不完整。' } # 简化语法避免与 Compose 产生转义歧义。
            $value = $Matches[1] # 保留引号内实际字符。
            if ($value.Contains('\')) { throw '含反斜杠的值请使用单引号，避免 Compose 双引号转义差异。' } # Windows 路径和转义文本使用单引号保持一致。
        } else { $value = ($raw -replace '\s+#.*$', '').Trim() } # 无引号值仅移除空格开头的行尾注释。
        if ($value.Contains('$')) { throw '环境值请勿使用美元符号或变量插值；随机密钥建议使用十六进制。' } # 与 Compose 的插值规则保持可预期。
        if ($null -eq [Environment]::GetEnvironmentVariable($name, 'Process')) { Set-ChildEnvironment $name $value } # 调用者已有环境优先。
    } # 结束环境文件逐行读取。
    $requiredSecrets = @('AICE_JWT_SECRET', 'AICE_INTERNAL_TOKEN') # 图形向导已将密码散列写库，不长期保存初始密码。
    if (-not $DesktopMode) { $requiredSecrets += 'AICE_ADMIN_PASSWORD' } # 保留原手工首次初始化模式的明确密码要求。
    foreach ($name in $requiredSecrets) { # 两个内部密钥仍必须配置且不能使用示例占位。
        $value = [Environment]::GetEnvironmentVariable($name, 'Process') # 读取最终有效值但不写入日志。
        if ([string]::IsNullOrWhiteSpace($value) -or $value.StartsWith('REPLACE_')) { throw "请设置 $name 并替换模板占位值。" } # 只提示缺失变量名。
    } # 结束必填凭证检查。
    if ([Text.Encoding]::UTF8.GetByteCount($env:AICE_JWT_SECRET) -lt 32) { throw '签名密钥至少需要三十二字节。' } # 与网关签名安全要求保持一致。
    if (-not $DesktopMode -and ([string]$env:AICE_ADMIN_PASSWORD).Length -lt 12) { throw '初始管理员密码至少使用十二个字符。' } # 避免首次启动误用短密码。
    if ([string]::IsNullOrWhiteSpace($env:AICE_SPACES)) { throw '请按模板设置 AICE_SPACES JSON 白名单。' } # 不让两端采用不同的空白配置。
    $spaces = $env:AICE_SPACES | ConvertFrom-Json # 使用 JSON 解析器验证，不运行内容。
    if ($null -eq $spaces -or @($spaces.PSObject.Properties).Count -ne 1 -or @($spaces.PSObject.Properties.Name)[0] -ne 'personal' -or [string]::IsNullOrWhiteSpace([string]$spaces.personal)) { throw 'AICE_SPACES 必须只配置 personal 到一个非空空间目录。' } # 明确默认空间的一致性约束，并拒绝错误字段而不执行内容。
    Set-ChildEnvironment 'AICE_SPACES_PERSONAL' ([string]$spaces.personal) # Java 默认空间目录与 Python 白名单保持同源。
} # 结束受限环境加载。
function Get-PythonExecutables { # Windows 虚拟环境启动器可能由基础解释器执行实际服务。
    $paths = @($venvPython) # 虚拟环境入口始终属于允许列表。
    $venvWindowless = Join-Path (Split-Path -Parent $venvPython) 'pythonw.exe' # 无控制台入口与标准解释器共享同一虚拟环境。
    if (Test-Path -LiteralPath $venvWindowless -PathType Leaf) { $paths += $venvWindowless } # 隐藏启动时实际可执行文件是 pythonw.exe。
    $config = Join-Path $projectRoot '.venv/pyvenv.cfg' # 不执行配置内容，仅提取明确的解释器路径。
    if (Test-Path -LiteralPath $config -PathType Leaf) { # 已有虚拟环境配置提供基础解释器身份。
        foreach ($line in [IO.File]::ReadAllLines($config)) { if ($line -match '^executable\s*=\s*(.+)$') { $base = Resolve-ProjectPath $Matches[1]; $paths += $base; $baseWindowless = Join-Path (Split-Path -Parent $base) 'pythonw.exe'; if (Test-Path -LiteralPath $baseWindowless -PathType Leaf) { $paths += $baseWindowless } } } # 仅识别标准路径字段并同步纳入基础解释器的无控制台入口。
    } # 结束虚拟环境配置读取。
    return $paths # 实际路径仍须与系统命令、启动时间及父子关系同时匹配。
} # 结束解释器路径列表读取。
function Get-ProcessSnapshot { # 一次 CIM 查询读取全部进程身份，供记录与写入前核验共用，避免多次查询拖慢启动。
    return @(Get-CimInstance Win32_Process | Select-Object ProcessId, ParentProcessId, Name, ExecutablePath, CommandLine) # 字段与停止核验保持一致。
} # 结束进程快照。
function Get-ProcessRecord([string]$Kind, $Process, $Snapshot) { # 写入系统报告的实际身份，不假定启动路径等于可执行路径。
    $info = @($Snapshot | Where-Object { [int]$_.ProcessId -eq [int]$Process.Id }) | Select-Object -First 1 # 从共享快照取由本次启动句柄标识的进程。
    if ($null -eq $info -or [string]::IsNullOrWhiteSpace($info.CommandLine) -or [string]::IsNullOrWhiteSpace($info.ExecutablePath)) { throw '无法读取新建进程身份，启动中止。' } # 身份不完整时不写入不可靠状态。
    return [ordered]@{ kind = $Kind; pid = $Process.Id; startedUtc = $Process.StartTime.ToUniversalTime().ToString('o'); executable = [string]$info.ExecutablePath; marker = $(if ($Kind -eq 'gateway') { $jarPath } else { $venvPython }); commandLine = [string]$info.CommandLine } # 只记录启动命令，无环境及凭证。
} # 结束新建进程身份记录。
function Test-ProcessExists([int]$Id) { # 区分“进程已经退出”与“当前无权读取进程”，避免把不可读的存活进程当作已退出。
    try { $null = [System.Diagnostics.Process]::GetProcessById($Id); return $true } # 编号仍对应系统中的一个实际进程。
    catch [ArgumentException] { } # 进程对象不可见时不能直接判定已退出，继续用系统监听表确认。
    catch { throw "无法确认进程 $Id 是否存在，拒绝删除运行记录；请人工核实后停止。" } # 权限不足等情况保留记录，避免留下无人管理的服务进程。
    $listening = @() # 只读取系统监听表，不终止任何进程。
    try { $listening = @(& netstat.exe -ano -p tcp 2>$null | Select-String -Pattern ('LISTENING\s+' + $Id + '\s*$')) } catch { $listening = @() } # 网络栈仍能看到无权限查询的进程。
    if ($listening.Count -gt 0) { return $true } # 同一编号仍在监听，说明进程实际存活。
    return $false # 进程对象与监听表都无法证明其存在，才允许清理记录。
} # 结束进程存在性判定。
function Resolve-OwnedProcess($Record, $Snapshot = $null) { # 停止前同时检查固定路径、进程标识与创建时间。
    foreach ($field in @('kind', 'pid', 'startedUtc', 'executable', 'marker', 'commandLine')) { if ($null -eq $Record.PSObject.Properties[$field]) { throw '进程记录缺少身份字段，拒绝停止；请人工核实旧记录。' } } # 旧记录不猜测升级。
    if ($Record.kind -notin @('gateway', 'capability')) { throw '进程记录类型不合法，拒绝停止。' } # 不允许记录扩展为任意命令。
    if ($null -ne $Record.PSObject.Properties['children']) { foreach ($child in @($Record.children)) { Resolve-OwnedProcess ([pscustomobject]$child) $Snapshot } } # 启动器已退出时也核验并回收被记录的实际解释器。
    $expected = if ($Record.kind -eq 'gateway') { $jarPath } else { $venvPython } # 固定项目路径由脚本重新计算。
    if (-not [string]::Equals([string]$Record.marker, $expected, [StringComparison]::OrdinalIgnoreCase)) { throw '进程记录不属于当前项目，拒绝停止。' } # 防止复制其他项目的状态文件。
    $candidate = Get-Process -Id ([int]$Record.pid) -ErrorAction SilentlyContinue # 已退出的旧进程无需处理。
    if ($null -eq $candidate) { # 读不到进程句柄时必须确认它确实已经退出。
        if (Test-ProcessExists ([int]$Record.pid)) { throw '记录中的进程仍存在却无法读取，拒绝删除运行记录；请人工核实后停止。' } # 不把权限不足当成进程已退出。
        return $null # 进程确实已经退出，允许调用方清理失效记录。
    } # 结束进程缺失分支。
    if ($candidate.StartTime.ToUniversalTime().ToString('o') -ne [string]$Record.startedUtc) { throw '进程编号已经复用，拒绝停止并保留记录。' } # 绝不只凭 PID 终止进程。
    $info = if ($null -ne $Snapshot) { @($Snapshot | Where-Object { [int]$_.ProcessId -eq [int]$candidate.Id }) | Select-Object -First 1 } else { Get-CimInstance Win32_Process -Filter "ProcessId = $($candidate.Id)" } # 启动阶段复用同一快照，停止阶段仍实时查询。
    if ($null -eq $info -or [string]::IsNullOrWhiteSpace($info.CommandLine) -or [string]::IsNullOrWhiteSpace($info.ExecutablePath)) { throw '无法核实进程命令，拒绝停止。' } # 缺少证据时不猜测身份。
    if (-not [string]::Equals([string]$info.ExecutablePath, [string]$Record.executable, [StringComparison]::OrdinalIgnoreCase)) { throw '进程可执行路径不匹配，拒绝停止。' } # 记录路径必须与实际进程一致。
    if ($Record.kind -eq 'gateway') { # Java 命令必须指向当前项目的固定产物。
        if ([IO.Path]::GetFileName($info.ExecutablePath) -notin @('java.exe', 'javaw.exe') -or $info.CommandLine -notmatch ('(?i)-jar\s+"?' + [regex]::Escape($jarPath) + '"?(?:\s|$)')) { throw '网关命令不匹配，拒绝停止。' } # 同时接受标准与无控制台入口，但仍限定精确产物路径。
    } elseif ($info.ExecutablePath -notin $pythonExecutables -or $info.CommandLine -notmatch '(?i)-m\s+uvicorn\s+aice\.main:app\s+--host\s+127\.0\.0\.1\s+--port\s+8000(?:\s|$)') { throw '能力服务命令不匹配，拒绝停止。' } # 允许虚拟环境入口或其已配置基础解释器，固定模块和监听参数。
    if (-not [string]::Equals([string]$info.CommandLine, [string]$Record.commandLine, [StringComparison]::Ordinal)) { throw '进程完整命令已变化，拒绝停止。' } # 命令必须与启动时的实际记录完全一致。
    return $candidate # 只返回已通过全部身份核验的进程。
} # 结束归属验证。
function Stop-ManagedProcess($Process) { # 回收已持有或已核验进程及其子进程，兼容 Windows 虚拟环境启动器。
    $Process.Refresh(); if ($Process.HasExited) { return } # 已自然退出时无需再次操作。
    foreach ($info in @(Get-CimInstance Win32_Process -Filter "ParentProcessId = $($Process.Id)")) { # 失败回收同样覆盖虚拟环境启动器创建的真实解释器。
        if ($info.Name -notin @('python.exe', 'pythonw.exe')) { continue } # 系统控制台宿主等其他子项不作为服务身份，也不对其执行终止。
        if ($info.ExecutablePath -notin $pythonExecutables -or $info.CommandLine -notmatch '(?i)-m\s+uvicorn\s+aice\.main:app\s+--host\s+127\.0\.0\.1\s+--port\s+8000(?:\s|$)') { throw '发现未能核验的后代进程，拒绝整树终止。' } # 不使用不加区分的进程树强杀。
        $child = Get-Process -Id $info.ProcessId -ErrorAction Stop # 获取该直接子进程的系统句柄。
        if ($child.StartTime.ToUniversalTime() -lt $Process.StartTime.ToUniversalTime()) { throw '后代创建时间异常，拒绝停止。' } # 防止父编号被复用后错误关联。
        Stop-ManagedProcess $child # 仅递归停止已经核验的解释器后代。
    } # 结束后代身份检查。
    $Process.Refresh(); if ($Process.HasExited) { return } # 子解释器退出后启动器可能已自然退出。
    Stop-Process -InputObject $Process -Force -ErrorAction Stop # 使用已持有的系统进程对象停止，避免重新按编号查找以及误杀未核验子进程。
    if (-not $Process.WaitForExit(5000)) { throw '已核验进程停止超时，请人工确认。' } # 释放端口后再允许后续启动。
} # 结束受管理进程树回收。
function Stop-LocalServices { # 仅管理本脚本创建并记录的本地服务。
    if (-not (Test-Path -LiteralPath $statePath)) { Write-Host '没有本地进程记录。'; return } # 不扫描并终止其他进程。
    $records = @((Get-Content -LiteralPath $statePath -Raw -Encoding UTF8 | ConvertFrom-Json) | ForEach-Object { $_ }) # 状态文件只按 JSON 数据解析。
    if ($records.Count -gt 2) { throw '进程记录数量异常，拒绝停止。' } # 限制状态文件允许的进程数量。
    $verified = @($records | ForEach-Object { Resolve-OwnedProcess $_ }) # 先验证整组身份，再执行任何停止操作。
    foreach ($process in $verified) { if ($null -ne $process) { Stop-ManagedProcess $process } } # 使用已核验进程作为树根停止，避免虚拟环境启动器留下子进程。
    $resolvedState = [IO.Path]::GetFullPath($statePath) # 删除前解析实际绝对路径。
    if ($resolvedState -ne (Join-Path $runtimeRoot 'run.json')) { throw '状态路径异常，拒绝删除。' } # 仅允许删除固定运行记录。
    Remove-Item -LiteralPath $resolvedState -Force # 保留日志、业务库、正文及全部缓存。
    Write-Host '已停止本脚本记录的本地服务，数据与日志保留。' # 不输出任何凭证。
} # 结束本地停止流程。
function Assert-FreePort([int]$Port) { # 在构建前确认不会启动到其他服务占用的端口。
    $listener = [Net.Sockets.TcpListener]::new([Net.IPAddress]::Loopback, $Port) # 检测与实际服务相同的回环地址。
    try { $listener.Start() } catch { throw "本机端口 $Port 已占用；请先确认原服务并停止，脚本不会接管它。" } finally { $listener.Stop() } # 立即释放检查用套接字。
} # 结束端口预检。
function Wait-BothHealth([string]$CapabilityUri, $CapabilityProcess, [string]$GatewayUri, $GatewayProcess) { # 同一循环同时探测两个健康端点，各自记录真实就绪时刻。
    $deadline = [DateTime]::UtcNow.AddSeconds($(if ($DesktopMode) { 45 } else { 60 })) # 双服务共享同一启动期限。
    $capabilityReady = $false # 能力层健康标记。
    $gatewayReady = $false # 网关健康标记。
    while (-not ($capabilityReady -and $gatewayReady)) { # 双健康门控：两个都健康才结束等待。
        if ([DateTime]::UtcNow -ge $deadline) { throw '服务六十秒内未就绪，请查看 runtime/logs；本次新建进程将被回收。' } # 超时统一报错，不泄漏响应内容。
        if (-not $capabilityReady) { # 已就绪的端点不再重复探测。
            $CapabilityProcess.Refresh(); if ($CapabilityProcess.HasExited) { throw '新服务已退出，请查看 runtime/logs 中对应日志。' } # 进程提前退出立即报告。
            try { $reply = Invoke-RestMethod -Uri $CapabilityUri -TimeoutSec 1; if ($reply.status -eq 'ok') { $capabilityReady = $true; Set-TimingMark 'capabilityHealthy' } } catch { } # 仅接受实际健康响应，短超时避免单次等待拖长。
        } # 结束能力层探测。
        if (-not $gatewayReady) { # 网关独立探测，不等待能力层先完成。
            $GatewayProcess.Refresh(); if ($GatewayProcess.HasExited) { throw '新服务已退出，请查看 runtime/logs 中对应日志。' } # 进程提前退出立即报告。
            try { $reply = Invoke-RestMethod -Uri $GatewayUri -TimeoutSec 1; if ($reply.status -eq 'ok') { $gatewayReady = $true; Set-TimingMark 'gatewayHealthy' } } catch { } # 仅接受实际健康响应，短超时避免单次等待拖长。
        } # 结束网关探测。
        if (-not ($capabilityReady -and $gatewayReady)) { Start-Sleep -Milliseconds 150 } # 150 毫秒轮询，缩短就绪判定延迟。
    } # 结束限时探活。
} # 结束双端点健康轮询。
try { # 无论成功失败，都恢复调用者环境。
    $pythonExecutables = @(Get-PythonExecutables) # 停止也能独立读取允许的真实解释器路径。
    if ($Stop -and -not $UseDocker) { Initialize-LocalPaths; Stop-LocalServices; return } # 本地停止只从当前环境或显式运行参数定位状态，不读取配置。
    if ($UseDocker -and ($VaultPath -or $RuntimePath)) { throw 'VaultPath 与 RuntimePath 仅用于本地模式；容器挂载以 Compose 配置为准。' } # 不静默忽略隔离参数。
    if (-not ($Stop -and $UseDocker)) { Import-LocalEnvironment } # 容器停止使用占位配置即可，不要求仍持有生产密钥。
    if ($UseDocker) { # 容器模式不检测本机 Java、Python 或 Maven。
        $docker = (Get-Command docker -ErrorAction Stop).Source # 明确要求 Docker 命令存在。
        Push-Location $projectRoot # Compose 相对路径始终以根目录解释。
        try { # 即使容器命令失败也恢复原目录。
            & $docker compose version # 提前检查 Compose 插件可用性。
            if ($LASTEXITCODE -ne 0) { throw 'Docker Compose 插件不可用。' } # 不继续执行未知工具版本。
            if ($Stop) { & $docker compose --env-file (Join-Path $projectRoot '.env.example') stop } else { & $docker compose --env-file $envPath up --build -d } # 自定义配置路径明确传给 Compose；停止无需实际密钥。
            if ($LASTEXITCODE -ne 0) { throw 'Docker Compose 操作失败，请查看终端错误。' } # 不把失败当作成功。
            if (-not $Stop) { Write-Host '容器已提交启动；请运行 docker compose ps 核实健康状态，桌面连接 http://127.0.0.1:8080。' } # 不声称健康检查已经通过。
        } finally { Pop-Location } # 恢复调用者所在目录。
        return # 容器模式不进入本地启动分支。
    } # 结束容器分支。
    $timingEnabled = $true # 以下进入本地启动流程，开始记录各阶段耗时。
    $timingMarks = [ordered]@{ scriptStart = $scriptStartedMs; envLoaded = [DateTimeOffset]::UtcNow.ToUnixTimeMilliseconds() }
    Resolve-GatewayPort # 端口设置在本地启动前统一校验，不改变容器端口。
    Initialize-LocalPaths # 容器提前返回，只有本地启动应用便携根约束。
    Set-TimingMark 'pathsReady'
    if (Test-Path -LiteralPath $statePath) { # 失效记录自动清理，仍存活的记录保留给用户核对。
        $stale = $true # 只有全部记录进程都已退出才视为过期。
        try { # 损坏或不可解析的记录不自动删除。
            $records = Get-Content -LiteralPath $statePath -Raw | ConvertFrom-Json
            foreach ($record in @($records)) { # 兼容网关与能力服务两条记录。
                $processIds = @($record.pid) + @($record.children | ForEach-Object { $_.pid }) # 能力层可能由启动器派生子进程。
                foreach ($processId in @($processIds | Where-Object { $_ })) { # 过滤空记录项，避免参数绑定异常被当作存活。
                    $process = $null # 默认视为已经退出。
                    try { $process = Get-Process -Id ([int]$processId) -ErrorAction Stop } catch { $process = $null } # 单个 PID 查询失败不影响其余记录。
                    if ($process) { $stale = $false; break } # 任一记录进程存活都拒绝启动。
                }
                if (-not $stale) { break }
            }
        } catch { $stale = $false }
        if (-not $stale) { # 进程仍在但服务未监听时视为上次启动未完成。
            $listening = $false
            try { $listening = [bool](Get-NetTCPConnection -State Listen -LocalPort $gatewayPort -ErrorAction Stop) } catch { $listening = $false }
            if (-not $listening) { $stale = $true }
        }
        if (-not $stale) { throw '已存在 runtime/run.json；请先执行 .\start.ps1 -Stop，核实并清理上一轮进程记录。' }
        Remove-Item -LiteralPath $statePath -Force
        Write-Host '已清理失效的运行记录（原进程均已退出）。'
    }
    Assert-FreePort 8000; Assert-FreePort $gatewayPort # 内部端口固定8000，外部端口读取界面保存的配置。
    if (-not (Test-Path -LiteralPath (Join-Path $vaultRoot '.git'))) { throw '正文目录缺少独立 Git 仓库标记；请先准备原仓库，本脚本不自动初始化或提交。' } # 同时支持普通仓库目录与工作树标记文件。
    Set-TimingMark 'prechecksDone'
    Initialize-LocalEnvironment # 依赖创建、安装、编译及版本探测前配置临时目录和字节码缓存。
    $null = Get-Command git -ErrorAction Stop # 网关审批需要系统已安装的 Git。
    Set-TimingMark 'runtimePrepared'
    if ($env:JAVA_HOME) { # 优先使用用户明确选择的 JDK。
        $javaExe = Join-Path $env:JAVA_HOME 'bin/java.exe'; $javacExe = Join-Path $env:JAVA_HOME 'bin/javac.exe' # Java 与编译器必须来自同一个 JDK。
        if (-not (Test-Path -LiteralPath $javaExe) -or -not (Test-Path -LiteralPath $javacExe)) { throw 'JAVA_HOME 必须指向包含 java 和 javac 的 JDK。' } # 不悄悄忽略错误的 JAVA_HOME。
    } else { # 未设置时从当前路径找到编译器并推导 JDK。
        $javacExe = (Get-Command javac -ErrorAction Stop).Source; $jdkRoot = Split-Path (Split-Path $javacExe -Parent) -Parent # 避免 Maven 使用另一套运行时。
        $javaExe = Join-Path $jdkRoot 'bin/java.exe'; Set-ChildEnvironment 'JAVA_HOME' $jdkRoot # 仅为本次构建和子进程设置 JDK。
    } # 结束 JDK 选择。
    Set-TimingMark 'javaChecked'
    $javaRunExe = Join-Path (Split-Path -Parent $javaExe) 'javaw.exe' # 无控制台入口用于后台启动，避免弹出命令行黑窗口。
    if (-not (Test-Path -LiteralPath $javaRunExe -PathType Leaf)) { $javaRunExe = $javaExe } # 精简运行时缺少 javaw 时退回标准入口。
    $javaVersion = (& $javacExe -version | Out-String) # 通过编译器标准输出检查 JDK，避免旧版 PowerShell 把 Java 标准错误版本信息当异常。
    if ($LASTEXITCODE -ne 0 -or $javaVersion -notmatch 'javac\s+(\d+)(?:\.|\s|$)' -or [int]$Matches[1] -lt 21) { throw '本地启动需要 JDK 21 或更新版本，请调整 JAVA_HOME。' } # Maven 以二十一为编译目标，较新完整 JDK 同样可用。
    $maven = if (-not $SkipBuild) { (Get-Command mvn -ErrorAction Stop).Source } else { $null } # 已打包桌面启动无需再次安装Maven。
    if (-not (Test-Path -LiteralPath $venvPython)) { # 干净机器首次创建项目隔离环境。
        $pythonCommand = Get-Command python -ErrorAction SilentlyContinue # 优先选择标准 Python 命令。
        if ($null -ne $pythonCommand) { $bootstrap = $pythonCommand.Source; $pythonArguments = @() } else { $bootstrap = (Get-Command py -ErrorAction Stop).Source; $pythonArguments = @('-3.11') } # 支持 Windows Python 启动器。
        & $bootstrap @pythonArguments -c 'import sys; sys.exit(0 if sys.version_info[:2] == (3, 11) else 1)' # 明确限制依赖验收过的 Python 版本，兼容旧版原生命令传参。
        if ($LASTEXITCODE -ne 0) { throw '请安装 Python 3.11 并加入路径，或使用 py 启动器。' } # 不尝试全局安装解释器。
        & $bootstrap @pythonArguments -m venv (Join-Path $projectRoot '.venv') # 仅在仓库内创建虚拟环境。
        if ($LASTEXITCODE -ne 0) { throw '创建项目虚拟环境失败。' } # 不继续使用半成品环境。
    } # 结束首次环境初始化。
    & $venvPython -c 'import sys; sys.exit(0 if sys.version_info[:2] == (3, 11) else 1)' # 已有虚拟环境也必须使用 Python 三点一一。
    if ($LASTEXITCODE -ne 0) { throw '现有虚拟环境不是 Python 3.11，请人工确认并重建项目虚拟环境。' } # 不向错误版本环境安装依赖。
    Set-TimingMark 'pythonChecked'
    & $venvPython -c 'import importlib.util, sys; sys.exit(0 if all(importlib.util.find_spec(m) is not None for m in sys.argv[1:]) else 1)' fastapi uvicorn pydantic yaml httpx chromadb fastembed bcrypt # 仅探测模块是否存在，避免旧版原生命令引号差异，不触发模型或本地服务。
    $missingDependencies = $LASTEXITCODE -ne 0 # 缺模块自动补齐；损坏安装可用显式依赖开关修复。
    if ($InstallDependencies -or $missingDependencies) { # 显式开关还可重新对齐固定依赖版本。
        & $venvPython -m pip install -r (Join-Path $projectRoot 'capability/requirements.txt') # 仅调用虚拟环境里的 pip。
        if ($LASTEXITCODE -ne 0) { throw '项目依赖安装失败，请检查包源和网络后重试。' } # 不启动不完整服务。
    } # 结束依赖安装。
    Set-TimingMark 'dependenciesReady'
    if (-not $SkipBuild) { # 桌面只运行随项目提供的已打包后端，不在每次启动重复编译。
        & $maven -B -f (Join-Path $projectRoot 'gateway/pom.xml') '-DskipTests' package # 手工脚本模式仍可按原规则打包。
        if ($LASTEXITCODE -ne 0) { throw '网关打包失败，未启动任何服务器。' } # 不使用过期产物掩盖构建失败。
    } # 结束可选构建。
    if (-not (Test-Path -LiteralPath $jarPath)) { throw '缺少已打包网关，请先完成项目构建。' } # 不下载或执行任意替代程序。
    Set-TimingMark 'jarReady'
    if ($DesktopMode) { # 原生向导必须先安全创建管理员再启动服务。
        $database = Join-Path $runtimeRoot 'gateway/app.db'; $username = if ($env:AICE_ADMIN_USERNAME) { $env:AICE_ADMIN_USERNAME } else { 'admin' } # 只读取固定业务库和预置账号。
        if (-not (Test-Path -LiteralPath $database -PathType Leaf)) { throw '管理员尚未初始化，请先完成桌面首次启动向导。' } # 不在PowerShell命令行拼接SQL或密码。
        Set-ChildEnvironment 'AICE_ADMIN_PASSWORD' '' # 桌面模式强制禁止明文预置密码，实际用户存在性由BootstrapUser查库复核。
        if (-not $username) { throw '管理员配置不完整，请核对首次向导结果。' } # 空账号不能退回默认并创建其他用户。
    } # 结束图形初始化前置检查。
    Set-TimingMark 'desktopReady'
    Set-ChildEnvironment 'AICE_VAULT_PATH' $vaultRoot # 两服务使用用户明确选择的同一正文路径。
    Set-ChildEnvironment 'AICE_DB_PATH' (Join-Path $runtimeRoot 'gateway/app.db') # 业务库独立于派生索引。
    Set-ChildEnvironment 'AICE_INDEX_PATH' (Join-Path $runtimeRoot 'index/fts.db') # 全文索引放在可重建目录。
    Set-ChildEnvironment 'AICE_VECTOR_PATH' (Join-Path $runtimeRoot 'index/chroma') # 向量索引不写入正文树。
    Set-ChildEnvironment 'AICE_EMBED_CACHE' (Join-Path $runtimeRoot 'index/embeddings.db') # 嵌入结果使用独立缓存。
    Set-ChildEnvironment 'AICE_CAPABILITY_URL' 'http://127.0.0.1:8000' # 本地服务间调用只走回环地址。
    Set-ChildEnvironment 'SERVER_ADDRESS' '127.0.0.1' # 本地 Java 也只监听本机。
    Set-ChildEnvironment 'SERVER_PORT' ([string]$gatewayPort) # Spring实际监听端口与桌面选择一致。
    $javaCdsDirectory = Join-Path $runtimeRoot 'java-cds' # 网关类共享归档缓存目录，属于可重建派生数据。
    $javaCdsArchive = Join-Path $javaCdsDirectory 'gateway.jsa' # 动态 AppCDS 归档文件。
    $javaCdsStamp = Join-Path $javaCdsDirectory 'gateway.stamp' # 记录生成归档时的 JDK 与 jar 指纹。
    $jarInfo = Get-Item -LiteralPath $jarPath # 读取网关产物元数据用于判断归档是否过期。
    $javaCdsExpected = ([IO.Path]::GetFullPath($javaExe) + '|' + $jarInfo.Length + '|' + $jarInfo.LastWriteTimeUtc.Ticks) # JDK 或 jar 变化后归档失效。
    $javaCdsCurrent = if (Test-Path -LiteralPath $javaCdsStamp) { [string](Get-Content -LiteralPath $javaCdsStamp -Raw -ErrorAction SilentlyContinue) } else { '' } # 读取现有归档指纹。
    if (-not (Test-Path -LiteralPath $javaCdsArchive) -or $javaCdsCurrent.Trim() -ne $javaCdsExpected) { # 归档缺失或过期时训练生成一次，后续启动直接复用。
        Remove-Item -LiteralPath $javaCdsArchive -Force -ErrorAction SilentlyContinue # 清掉过期归档。
        Remove-Item -LiteralPath $javaCdsStamp -Force -ErrorAction SilentlyContinue # 清掉过期指纹。
        $cdsTemp = $javaCdsArchive + '.tmp' # 训练先写临时归档，成功后替换。
        Remove-Item -LiteralPath $cdsTemp -Force -ErrorAction SilentlyContinue # 清理上次失败残留。
        $cdsArguments = @(('"-XX:ArchiveClassesAtExit=' + $cdsTemp + '"'), '-Xms64m', '-Xmx256m', '-Dspring.jmx.enabled=false', '-Dspring.main.banner-mode=off', '-Daice.cds.training=true', '-jar', ('"' + $jarPath + '"'), '--server.port=0') # 训练运行使用随机端口并在就绪后正常退出以写出归档。
        try {
            $cdsProcess = Start-Process -FilePath $javaExe -ArgumentList $cdsArguments -WorkingDirectory (Join-Path $projectRoot 'gateway') -RedirectStandardOutput (Join-Path $runtimeRoot 'logs/gateway-cds.stdout.log') -RedirectStandardError (Join-Path $runtimeRoot 'logs/gateway-cds.stderr.log') -WindowStyle Hidden -PassThru # 训练输出独立记录，不影响正式网关日志。
            $null = $cdsProcess.Handle # 先缓存进程句柄，WaitForExit 后才能可靠读取退出码。
            $cdsExited = $cdsProcess.WaitForExit(45000) # 最多等待四十五秒，避免训练挂起拖住启动。
            if ($cdsExited -and $cdsProcess.ExitCode -eq 0 -and (Test-Path -LiteralPath $cdsTemp) -and ((Get-Item -LiteralPath $cdsTemp).Length -gt 1048576)) { # 只有正常退出并产出完整归档才算成功。
                Move-Item -LiteralPath $cdsTemp -Destination $javaCdsArchive -Force # 发布归档。
                [IO.File]::WriteAllText($javaCdsStamp, $javaCdsExpected, [Text.UTF8Encoding]::new($false)) # 记录指纹，JDK 或 jar 变化后重新训练。
            } else { # 训练失败或超时只跳过加速，不影响正式启动。
                if (-not $cdsProcess.HasExited) { try { $cdsProcess.Kill() } catch { } } # 回收本次训练进程。
                Remove-Item -LiteralPath $cdsTemp -Force -ErrorAction SilentlyContinue # 删除不完整归档。
            } # 结束训练结果判断。
        } catch { Remove-Item -LiteralPath $cdsTemp -Force -ErrorAction SilentlyContinue } # 归档生成失败只跳过加速。
    } # 结束归档准备。
    $pythonExecutables = @(Get-PythonExecutables) # 首次创建虚拟环境后重新读取基础解释器身份。
    $javaTemp = Join-Path $runtimeRoot 'tmp/java' # Java 与本地共享临时目录分开，专供虚拟机和 SQLite 解包。
    $javaArguments = @('-XX:-UsePerfData', '-Xms64m', '-Xmx256m', '-Dspring.jmx.enabled=false', '-Dspring.main.banner-mode=off', ('"-Djava.io.tmpdir=' + $javaTemp + '"'), ('"-Dorg.sqlite.tmpdir=' + $javaTemp + '"')) # 固定小堆并关闭无用启动项，不改变稳态性能。
    if (Test-Path -LiteralPath $javaCdsArchive) { $javaArguments += ('"-XX:SharedArchiveFile=' + $javaCdsArchive + '"') } # 归档存在时启用 AppCDS 加速类加载。
    $javaArguments += @('-jar', ('"' + $jarPath + '"')) # 产物仍紧跟在执行参数后。
    $javaProcess = Start-Process -FilePath $javaRunExe -ArgumentList $javaArguments -WorkingDirectory (Join-Path $projectRoot 'gateway') -RedirectStandardOutput (Join-Path $runtimeRoot 'logs/gateway.stdout.log') -RedirectStandardError (Join-Path $runtimeRoot 'logs/gateway.stderr.log') -WindowStyle Hidden -PassThru # 先拉起最慢的网关，与能力层并行冷启动。
    $started.Add($javaProcess) # 网关也仅登记当前启动实例。
    Set-TimingMark 'gatewaySpawned'
    $pythonProcess = Start-Process -FilePath $servicePythonWindowless -ArgumentList @('-m', 'uvicorn', 'aice.main:app', '--host', '127.0.0.1', '--port', '8000') -WorkingDirectory (Join-Path $projectRoot 'capability') -RedirectStandardOutput (Join-Path $runtimeRoot 'logs/capability.stdout.log') -RedirectStandardError (Join-Path $runtimeRoot 'logs/capability.stderr.log') -WindowStyle Hidden -PassThru # 能力层同时拉起，不再等待能力层健康后才启动 Java。
    $started.Add($pythonProcess) # 一经启动立即登记，以便后续失败时回收。
    Set-TimingMark 'capabilitySpawned'
    Wait-BothHealth 'http://127.0.0.1:8000/health' $pythonProcess "http://127.0.0.1:$gatewayPort/v1/health" $javaProcess # 双健康门控：同一循环探测两个端点，各自记录真实就绪时刻。
    $processSnapshot = Get-ProcessSnapshot # 一次快照同时用于两份进程记录与写入前核验。
    $pythonRecord = Get-ProcessRecord 'capability' $pythonProcess $processSnapshot # 记录启动器实际路径与完整命令。
    $pythonChildren = @() # 保存启动器直接创建且已核验的实际运行解释器。
    foreach ($childInfo in @($processSnapshot | Where-Object { [int]$_.ParentProcessId -eq [int]$pythonProcess.Id })) { # 仅使用本次持有启动器的直接子进程。
        if ($childInfo.Name -notin @('python.exe', 'pythonw.exe')) { continue } # 不把系统控制台宿主等非服务子项纳入状态或停止范围。
        if ($childInfo.ExecutablePath -notin $pythonExecutables -or $childInfo.CommandLine -notmatch '(?i)-m\s+uvicorn\s+aice\.main:app\s+--host\s+127\.0\.0\.1\s+--port\s+8000(?:\s|$)') { throw '能力服务出现未能核实的子进程，请人工确认。' } # 不把任意后代纳入停止范围。
        $childProcess = Get-Process -Id $childInfo.ProcessId -ErrorAction Stop; $started.Add($childProcess) # 核验后立即保留句柄用于失败回收。
        $pythonChildren += Get-ProcessRecord 'capability' $childProcess $processSnapshot # 保存基础解释器真实路径和独立创建时间。
    } # 结束实际解释器子进程核验。
    $pythonRecord.children = $pythonChildren # 启动器退出后仍可通过子记录安全停止服务。
    $records = @($pythonRecord, (Get-ProcessRecord 'gateway' $javaProcess $processSnapshot)) # 不保存环境、用户名密码或任何令牌。
    foreach ($record in $records) { $null = @(Resolve-OwnedProcess ([pscustomobject]$record) $processSnapshot) } # 写入前用同一快照再次核验实际进程身份与完整命令。
    [IO.File]::WriteAllText($statePath, (ConvertTo-Json -InputObject $records -Depth 6), [Text.UTF8Encoding]::new($false)) # 仅成功启动后写入供停止使用的完整状态。
    Set-TimingMark 'recordWritten'
    Save-TimingRecord 'success' # 写入本次本地启动各阶段耗时。
    Write-Host "本地服务健康检查通过；桌面连接 http://127.0.0.1:$gatewayPort，停止使用 .\start.ps1 -Stop。" # 只展示本地入口与停止方式。
} catch { # 启动失败时只回收当前脚本持有的进程实例。
    Save-TimingRecord 'failed' # 失败时也保留已到达阶段的耗时便于定位。
    foreach ($process in $started) { try { Stop-ManagedProcess $process } catch { Write-Warning '本次新建进程未能自动回收，请根据日志人工核实。' } } # 只回收本次持有的进程树，不扫描端口或杀死其他服务。
    throw # 将原始失败交给调用者，不能伪装启动成功。
} finally { # 恢复当前进程，异步子进程保留启动时环境副本。
    foreach ($name in $savedEnvironment.Keys) { [Environment]::SetEnvironmentVariable($name, $savedEnvironment[$name], 'Process') } # 空原值会恢复为未设置状态。
} # 结束统一清理边界。
