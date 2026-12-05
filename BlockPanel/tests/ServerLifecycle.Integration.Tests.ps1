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

function Get-OwnerToken {
    $body = @{ username = "admin"; password = $script:OwnerPassword } | ConvertTo-Json -Compress
    return (Invoke-RestMethod -Method Post -Uri "$script:PanelUrl/api/login" -ContentType "application/json" -Body $body).token
}

function Invoke-PlayerApi([string]$Path, [hashtable]$Headers, $Body = $null) {
    $params = @{ Method = "Get"; Uri = "$script:PanelUrl$Path"; Headers = $Headers }
    if ($null -ne $Body) {
        $params.Method = "Post"
        $params.ContentType = "application/json"
        $params.Body = $Body | ConvertTo-Json -Compress
    }
    return Invoke-RestMethod @params
}

Describe "BlockPanel runtime lifecycle" {
    It "starts, manages a player, and stops Fabric and Paper in isolation" {
        $headers = @{ Authorization = "Bearer $(Get-OwnerToken)" }
        $world = "world_seed_2098004362385192995"
        if (!(Test-Path -LiteralPath (Join-Path $script:ServerRoot "$world\level.dat"))) {
            $world = "world"
        }
        $world | Should Not BeNullOrEmpty

        foreach ($runtime in @("fabric", "paper")) {
            try {
                $selection = Invoke-PlayerApi "/api/runtime" $headers @{ runtime = $runtime; world = $world }
                $selection.runtime | Should Be $runtime
                $started = Invoke-PlayerApi "/api/start" $headers @{}
                $started.ok | Should Be $true

                $ready = $false
                for ($attempt = 0; $attempt -lt 90; $attempt++) {
                    Start-Sleep -Seconds 1
                    $status = Invoke-PlayerApi "/api/status" $headers
                    if ($status.running -and $status.managementReady -and $status.runtime -eq $runtime) {
                        $ready = $true
                        break
                    }
                    if ($status.operationError) { throw "Server start failed for $runtime." }
                }
                $ready | Should Be $true

                (Invoke-PlayerApi "/api/players" $headers).players | Should Not BeNullOrEmpty
                (Invoke-PlayerApi "/api/settings/chunks" $headers).viewDistance | Should BeGreaterThan 0

                $player = "Test${runtime}Probe"
                (Invoke-PlayerApi "/api/add" $headers @{ name = $player; role = "Игрок" }).ok | Should Be $true
                (Invoke-PlayerApi "/api/mode" $headers @{ name = $player; uuid = ""; mode = "Творческий" }).ok | Should Be $true
                (Invoke-PlayerApi "/api/role" $headers @{ name = $player; uuid = ""; role = "Модератор" }).ok | Should Be $true
                (Invoke-PlayerApi "/api/keep-inventory" $headers @{ name = $player; uuid = ""; enabled = $true }).ok | Should Be $true

                $row = (Invoke-PlayerApi "/api/players" $headers).players | Where-Object name -eq $player
                $row.mode | Should Be "Творческий"
                $row.role | Should Be "Модератор"
                $row.keepInventory | Should Be $true
            } finally {
                $status = Invoke-PlayerApi "/api/status" $headers
                if ($status.running) { Invoke-PlayerApi "/api/stop" $headers @{} | Out-Null }
                for ($attempt = 0; $attempt -lt 30; $attempt++) {
                    Start-Sleep -Seconds 1
                    if (!(Invoke-PlayerApi "/api/status" $headers).running) { break }
                }
                (Invoke-PlayerApi "/api/status" $headers).running | Should Be $false
            }
        }
    }
}
