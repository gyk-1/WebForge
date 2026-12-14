param([string] $Directory = (Join-Path $PSScriptRoot '../../../target/vue-admission-benchmark'))

$ErrorActionPreference = 'Stop'
$rounds = Import-Csv -LiteralPath (Join-Path $Directory 'rounds.csv')
$samples = Import-Csv -LiteralPath (Join-Path $Directory 'samples.csv')
$key = { "$($_.probe)|$($_.scenario)|$($_.workers)" }
$byGroup = $samples | Group-Object -Property $key -AsHashTable -AsString
$results = foreach ($group in ($rounds | Group-Object -Property $key)) {
    $rows = $group.Group
    $first = $rows[0]
    [long[]] $durations = $byGroup[$group.Name] | ForEach-Object { [long]$_.elapsed_ns }
    [array]::Sort($durations)
    $count = ($rows | Measure-Object -Property requests -Sum).Sum
    if ($durations.Count -ne $count) { throw "Missing samples for $($group.Name)" }
    $ms = ($rows | Measure-Object -Property elapsed_ms -Sum).Sum
    $quotaCalls = ($rows | Measure-Object -Property quota_calls -Sum).Sum
    $quotaMs = ($rows | Measure-Object -Property quota_total_ms -Sum).Sum
    [pscustomobject]@{
        probe = $first.probe
        scenario = $first.scenario
        workers = [int]$first.workers
        rounds = $rows.Count
        requests = $count
        created = ($rows | Measure-Object -Property created -Sum).Sum
        replayed = ($rows | Measure-Object -Property replayed -Sum).Sum
        capacity_rejected = ($rows | Measure-Object -Property capacity_rejected -Sum).Sum
        requests_per_s = [Math]::Round($count * 1000 / $ms, 1)
        p50_ms = [Math]::Round($durations[[int][Math]::Ceiling(.5 * $count) - 1] / 1e6, 2)
        p95_ms = [Math]::Round($durations[[int][Math]::Ceiling(.95 * $count) - 1] / 1e6, 2)
        p99_ms = [Math]::Round($durations[[int][Math]::Ceiling(.99 * $count) - 1] / 1e6, 2)
        quota_calls = $quotaCalls
        mean_quota_query_ms = if ($quotaCalls) { [Math]::Round($quotaMs / $quotaCalls, 2) } else { $null }
    }
}
$sorted = $results | Sort-Object workers,scenario,probe
$sorted | Export-Csv -LiteralPath (Join-Path $Directory 'summary.csv') -NoTypeInformation -Encoding UTF8
$sorted | Format-Table workers,scenario,probe,requests_per_s,p95_ms,p99_ms,quota_calls
