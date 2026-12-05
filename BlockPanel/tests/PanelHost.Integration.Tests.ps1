$ErrorActionPreference = "Stop"

$script:PanelUrl = $env:BLOCKPANEL_TEST_URL
$script:ServerRoot = $env:BLOCKPANEL_TEST_ROOT
if ([string]::IsNullOrWhiteSpace($script:PanelUrl) -or [string]::IsNullOrWhiteSpace($script:ServerRoot)) {
    throw "Set BLOCKPANEL_TEST_URL and BLOCKPANEL_TEST_ROOT to an isolated test instance."
}

$passwordFile = Join-Path $script:ServerRoot "Панель-пароль.txt"
$passwordText = [IO.File]::ReadAllText($passwordFile)
$passwordMatch = [regex]::Match($passwordText, "(?m)^Пароль панели:\s*(\S+)")
if (!$passwordMatch.Success) { throw "Test panel password file is invalid." }
$script:OwnerPassword = $passwordMatch.Groups[1].Value

function Get-TestToken([string]$Username, [string]$Password) {
    $body = @{ username = $Username; password = $Password } | ConvertTo-Json -Compress
    $response = Invoke-RestMethod -Method Post -Uri "$script:PanelUrl/api/login" -ContentType "application/json" -Body $body
    return $response.token
}

function Invoke-TestStatusCode([scriptblock]$Request) {
    try {
        & $Request | Out-Null
        return 200
    } catch {
        if ($_.Exception.Response) { return [int]$_.Exception.Response.StatusCode }
        throw
    }
}

function Invoke-TestApi([string]$Path, [string]$Method, [string]$Token, $Body) {
    $headers = @{ Authorization = "Bearer $Token" }
    if ($null -eq $Body) {
        return Invoke-RestMethod -Method $Method -Uri "$script:PanelUrl$Path" -Headers $headers
    }
    return Invoke-RestMethod -Method $Method -Uri "$script:PanelUrl$Path" -Headers $headers -ContentType "application/json" -Body ($Body | ConvertTo-Json -Compress)
}

Describe "BlockPanel PanelHost integration" {
    It "serves the dashboard and both assets" {
        (Invoke-WebRequest -UseBasicParsing -Uri "$script:PanelUrl/").StatusCode | Should Be 200
        (Invoke-WebRequest -UseBasicParsing -Uri "$script:PanelUrl/app.js").StatusCode | Should Be 200
        (Invoke-WebRequest -UseBasicParsing -Uri "$script:PanelUrl/styles.css").StatusCode | Should Be 200
    }

    It "rejects unauthenticated API access" {
        Invoke-TestStatusCode { Invoke-WebRequest -UseBasicParsing -Uri "$script:PanelUrl/api/status" } | Should Be 401
    }

    It "rejects an incorrect owner password without returning a token" {
        $body = @{ username = "admin"; password = "not-the-panel-password" } | ConvertTo-Json -Compress
        Invoke-TestStatusCode { Invoke-WebRequest -UseBasicParsing -Method Post -Uri "$script:PanelUrl/api/login" -ContentType "application/json" -Body $body } | Should Be 401
    }

    It "authenticates the owner and returns a valid session" {
        $token = Get-TestToken "admin" $script:OwnerPassword
        $session = Invoke-TestApi "/api/session" "Get" $token $null
        $session.username | Should Be "admin"
        $session.role | Should Be "owner"
    }

    It "reports the selected existing world and current server state" {
        $token = Get-TestToken "admin" $script:OwnerPassword
        $runtime = Invoke-TestApi "/api/runtime" "Get" $token $null
        (@($runtime.worlds) -contains [string]$runtime.world) | Should Be $true
        (Test-Path -LiteralPath (Join-Path $script:ServerRoot "$($runtime.world)\level.dat")) | Should Be $true
        $status = Invoke-TestApi "/api/status" "Get" $token $null
        $status.running | Should Be $false
    }

    It "rejects invalid runtime and world selections" {
        $token = Get-TestToken "admin" $script:OwnerPassword
        $body = @{ runtime = "invalid"; world = "missing-world" }
        Invoke-TestStatusCode { Invoke-WebRequest -UseBasicParsing -Method Post -Uri "$script:PanelUrl/api/runtime" -Headers @{Authorization="Bearer $token"} -ContentType "application/json" -Body ($body | ConvertTo-Json -Compress) } | Should Be 400
    }

    It "keeps helper credentials limited to helper permissions" {
        $ownerToken = Get-TestToken "admin" $script:OwnerPassword
        $account = "codex_test_helper"
        $helperPassword = "temporary-test-password-24"
        Invoke-TestApi "/api/accounts" "Post" $ownerToken @{ username = $account; password = $helperPassword } | Should Not BeNullOrEmpty
        try {
            $helperToken = Get-TestToken $account $helperPassword
            $helperSession = Invoke-TestApi "/api/session" "Get" $helperToken $null
            $helperSession.role | Should Be "helper"
            Invoke-TestStatusCode { Invoke-WebRequest -UseBasicParsing -Method Post -Uri "$script:PanelUrl/api/start" -Headers @{Authorization="Bearer $helperToken"} -ContentType "application/json" -Body "{}" } | Should Be 403
        } finally {
            Invoke-TestApi "/api/accounts/$account" "Delete" $ownerToken $null | Out-Null
        }
    }

    It "invalidates logged-out sessions" {
        $token = Get-TestToken "admin" $script:OwnerPassword
        Invoke-TestApi "/api/logout" "Post" $token @{} | Out-Null
        Invoke-TestStatusCode { Invoke-WebRequest -UseBasicParsing -Uri "$script:PanelUrl/api/session" -Headers @{Authorization="Bearer $token"} } | Should Be 401
    }

    It "returns not found for unlisted static files" {
        Invoke-TestStatusCode { Invoke-WebRequest -UseBasicParsing -Uri "$script:PanelUrl/Панель-пароль.txt" } | Should Be 404
    }
}
