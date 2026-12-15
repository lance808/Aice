#Requires -Version 5.1
<#
.SYNOPSIS
    把外部 AI 客户端接入本机 Aice：创建（或轮换）一个「工具」凭证，写入 .env.ai，并做冒烟验证。

.DESCRIPTION
    只走官方网关接口，不直接改业务库：
      1. POST /v1/auth/login       用管理员密码换取 JWT（密码只在内存中停留）
      2. GET  /v1/tools            查找同名工具
      3. POST /v1/tools            首次创建工具并签发一次性令牌
         或 POST /v1/tools/{id}/rotate-token  轮换已有工具令牌
      4. 把明文令牌写入应用根的 .env.ai（收紧 ACL），控制台只显示前缀
      5. GET /v1/models 与 POST /v1/retrieve 冒烟，确认「读」通路可用

    工具能力（read/write）决定令牌档位；write 只意味着可向 pending/ 提交候选正文，
    绝不意味着可批准。审批必须由人在桌面完成。

.PARAMETER BaseUrl
    网关地址，默认 http://127.0.0.1:1008。

.PARAMETER Username
    管理员账号；省略时读取 .env 的 AICE_ADMIN_USERNAME，再省略则提示输入。

.PARAMETER Space
    绑定的逻辑空间，默认 personal。

.PARAMETER ToolName
    工具显示名，默认 DeepSeek Harness。

.PARAMETER Capabilities
    工具能力，默认 read,write。只读接入可传 read。

.PARAMETER Rotate
    强制轮换同名工具已存在的令牌（旧令牌立即吊销）。

.PARAMETER SkipSmoke
    跳过模型与检索冒烟。

.EXAMPLE
    powershell -NoProfile -ExecutionPolicy Bypass -File .\scripts\aice_ai_connect.ps1

.EXAMPLE
    $env:AICE_ADMIN_PASSWORD = '一次性密码'; .\scripts\aice_ai_connect.ps1 -Capabilities read -SkipSmoke

.NOTES
    令牌明文只写本机 .env.ai；不要提交、不要贴到聊天记录或日志里。
#>
[CmdletBinding()]
param(
    [string]$BaseUrl = 'http://127.0.0.1:1008',
    [string]$Username,
    [string]$Space = 'personal',
    [string]$ToolName = 'DeepSeek Harness',
    [string[]]$Capabilities = @('read', 'write'),
    [switch]$Rotate,
    [switch]$SkipSmoke
)

$ErrorActionPreference = 'Stop'

function Get-AiceRoot {
    return (Resolve-Path (Join-Path $PSScriptRoot '..')).Path
}

function Read-DotEnvFile {
    param([string]$Path)
    $map = @{}
    if (-not (Test-Path -LiteralPath $Path)) { return $map }
    foreach ($line in [System.IO.File]::ReadAllLines($Path)) {
        if ($line -match '^\s*#' -or $line -match '^\s*$') { continue }
        if ($line -match '^\s*([A-Za-z_][A-Za-z0-9_]*)\s*=\s*(.*)$') {
            $value = $matches[2].Trim()
            if ($value.Length -ge 2 -and (($value.StartsWith("'") -and $value.EndsWith("'")) -or ($value.StartsWith('"') -and $value.EndsWith('"')))) {
                $value = $value.Substring(1, $value.Length - 2)
            }
            $map[$matches[1]] = $value
        }
    }
    return $map
}

function ConvertTo-JsonBody {
    param($Object)
    return ($Object | ConvertTo-Json -Depth 6 -Compress)
}

function Get-ErrorPayload {
    param($ErrorRecord)
    $status = 0
    if ($ErrorRecord.Exception -and $ErrorRecord.Exception.Response) {
        $status = [int]$ErrorRecord.Exception.Response.StatusCode
    }
    $message = $null
    if ($ErrorRecord.ErrorDetails -and $ErrorRecord.ErrorDetails.Message) {
        $message = $ErrorRecord.ErrorDetails.Message
    }
    $code = $null
    if ($message) {
        try {
            $parsed = $message | ConvertFrom-Json
            if ($parsed.message) { $message = $parsed.message }
            if ($parsed.code) { $code = $parsed.code }
        } catch { }
    }
    if (-not $message) { $message = $ErrorRecord.Exception.Message }
    return [pscustomobject]@{ Status = $status; Code = $code; Message = $message }
}

function Invoke-AiceApi {
    param(
        [Parameter(Mandatory = $true)][string]$Method,
        [Parameter(Mandatory = $true)][string]$Path,
        [hashtable]$Headers = @{},
        [string]$Body
    )
    $uri = $BaseUrl.TrimEnd('/') + $Path
    $requestArgs = @{
        Method      = $Method
        Uri         = $uri
        Headers     = $Headers
        TimeoutSec  = 30
        ErrorAction = 'Stop'
    }
    if ($null -ne $Body) {
        $requestArgs['ContentType'] = 'application/json; charset=utf-8'
        $requestArgs['Body'] = [System.Text.Encoding]::UTF8.GetBytes($Body)
    }
    try {
        return Invoke-RestMethod @requestArgs
    } catch {
        $info = Get-ErrorPayload $_
        $suffix = if ($info.Code) { " (code=$($info.Code))" } else { '' }
        throw ("请求失败 HTTP {0}{1}: {2}  [{3} {4}]" -f $info.Status, $suffix, $info.Message, $Method, $Path)
    }
}

function Set-PrivateFileAcl {
    param([string]$Path)
    try {
        $who = [System.Security.Principal.WindowsIdentity]::GetCurrent().Name
        $null = & icacls.exe $Path /inheritance:r /grant:r "${who}:(R,W)" /quiet 2>&1
        if ($LASTEXITCODE -ne 0) { throw "icacls 退出码 $LASTEXITCODE" }
        return $true
    } catch {
        Write-Warning "收紧 .env.ai 权限失败（文件已写入，请自行确认访问范围）：$($_.Exception.Message)"
        return $false
    }
}

Write-Host '== Aice AI 接入 ==' -ForegroundColor Cyan

$root = Get-AiceRoot
$envMap = Read-DotEnvFile (Join-Path $root '.env')

if (-not $Username) { $Username = $envMap['AICE_ADMIN_USERNAME'] }
if (-not $Username) { $Username = $env:AICE_ADMIN_USERNAME }
if (-not $Username) { $Username = Read-Host '管理员账号' }
if (-not $Username) { throw '缺少管理员账号' }

# 健康检查：确认目标就是正在运行的 Aice，而不是别的服务。
$health = Invoke-AiceApi -Method 'GET' -Path '/v1/health'
if ($health.status -ne 'ok') { throw "健康检查异常：$($health.status)" }
Write-Host "网关: $BaseUrl (ok)" -ForegroundColor DarkGray

$plainPassword = $env:AICE_ADMIN_PASSWORD
if (-not $plainPassword) {
    $secure = Read-Host '管理员密码（仅本次内存使用，不写入文件）' -AsSecureString
    $credential = New-Object System.Net.NetworkCredential('', $secure)
    $plainPassword = $credential.Password
}
if (-not $plainPassword) { throw '密码为空' }

Write-Host "账号: $Username" -ForegroundColor DarkGray

$login = Invoke-AiceApi -Method 'POST' -Path '/v1/auth/login' -Body (ConvertTo-JsonBody @{
        username = $Username
        password = $plainPassword
    })
$plainPassword = $null
$jwt = $login.data.token
if (-not $jwt) { throw '登录响应缺少 token' }
$auth = @{ Authorization = "Bearer $jwt" }
Write-Host '登录成功（JWT 有效期内仅用于本次接入）' -ForegroundColor DarkGray

# 查找同名工具；-Rotate 时直接轮换，否则复用或新建。
$tools = (Invoke-AiceApi -Method 'GET' -Path '/v1/tools' -Headers $auth).data
$existing = $null
foreach ($tool in @($tools)) {
    if ($tool -and $tool.name -eq $ToolName) { $existing = $tool; break }
}

$toolId = $null
$key = $null
$prefix = $null

if ($existing -and -not $Rotate) {
    throw ("工具「{0}」已存在（{1}）。明文令牌只在创建/轮换时返回，请加 -Rotate 轮换一个新令牌。" -f $ToolName, $existing.id)
}

if ($existing -and $Rotate) {
    $rotated = Invoke-AiceApi -Method 'POST' -Path ("/v1/tools/{0}/rotate-token" -f [uri]::EscapeDataString($existing.id)) -Headers $auth -Body '{}'
    $toolId = $existing.id
    $key = $rotated.data.key
    $prefix = $rotated.data.prefix
    Write-Host "已轮换工具令牌: $($existing.id)" -ForegroundColor DarkGray
} else {
    $created = Invoke-AiceApi -Method 'POST' -Path '/v1/tools' -Headers $auth -Body (ConvertTo-JsonBody @{
            name        = $ToolName
            kind        = 'MCP'
            endpoint    = 'mcp://local'
            description = '通过 REST（/v1/retrieve、/v1/chat）读写 Aice 记忆库的外部 AI 客户端'
            caps        = @($Capabilities)
            space       = $Space
        })
    $toolId = $created.data.id
    $key = $created.data.key
    $prefix = $created.data.prefix
    Write-Host "已创建工具: $toolId" -ForegroundColor DarkGray
}

if (-not $key) { throw '响应缺少一次性令牌' }

# 写入应用根 .env.ai；只在这里落盘，控制台不回显明文。
$envAiPath = Join-Path $root '.env.ai'
$lines = @(
    '# Aice AI 用户凭证；由 scripts/aice_ai_connect.ps1 生成，禁止提交或外传。'
    "# 生成时间: $(Get-Date -Format 'yyyy-MM-dd HH:mm:ss zzz')"
    "AICE_BASE_URL=$($BaseUrl.TrimEnd('/'))"
    "AICE_SPACE=$Space"
    "AICE_TOOL_ID=$toolId"
    "AICE_API_KEY=$key"
)
$utf8 = New-Object System.Text.UTF8Encoding($false)
[System.IO.File]::WriteAllText($envAiPath, (($lines -join "`r`n") + "`r`n"), $utf8)
$aclOk = Set-PrivateFileAcl $envAiPath
Write-Host ("凭证已写入: {0}（前缀 {1}，ACL {2}）" -f $envAiPath, $prefix, $(if ($aclOk) { '已收紧' } else { '未确认' })) -ForegroundColor Green

$key = $null
$jwt = $null
Remove-Variable jwt, plainPassword -ErrorAction SilentlyContinue

if (-not $SkipSmoke) {
    # 重新从文件读取，顺带验证客户端读取路径。
    $cfg = Read-DotEnvFile $envAiPath
    $keyHeader = @{ 'X-API-Key' = $cfg['AICE_API_KEY'] }
    $spaceValue = $cfg['AICE_SPACE']

    try {
        $models = Invoke-AiceApi -Method 'GET' -Path ("/v1/models?space={0}" -f [uri]::EscapeDataString($spaceValue)) -Headers $keyHeader
        $modelCount = @($models.data).Count
        Write-Host "冒烟 GET /v1/models: ok（$modelCount 个模型）" -ForegroundColor Green
    } catch {
        Write-Warning "冒烟 GET /v1/models 失败：$($_.Exception.Message)"
    }

    try {
        $retrieve = Invoke-AiceApi -Method 'POST' -Path '/v1/retrieve' -Headers $keyHeader -Body (ConvertTo-JsonBody @{
                query = '接入'
                space = $spaceValue
                topK  = 3
                mode  = 'fts'
            })
        $chunks = @($retrieve.data.chunks)
        Write-Host "冒烟 POST /v1/retrieve: ok（$($chunks.Count) 个切片）" -ForegroundColor Green
    } catch {
        Write-Warning "冒烟 POST /v1/retrieve 失败：$($_.Exception.Message)"
    }
}

Write-Host ''
Write-Host '下一步：' -ForegroundColor Cyan
Write-Host '  .\.venv\Scripts\python.exe .\scripts\aice_ai_client.py access'
Write-Host '  .\.venv\Scripts\python.exe .\scripts\aice_ai_client.py search "关键词" --mode rrf'
Write-Host '  .\.venv\Scripts\python.exe .\scripts\aice_ai_client.py ask "问题"'
Write-Host '撤销：桌面「工具接入」页轮换/暂停，或 DELETE /v1/api-keys/{id}（需 JWT）。'
