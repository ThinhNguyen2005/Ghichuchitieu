[CmdletBinding()]
param([string]$Base)

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'
$repo = (Resolve-Path (Join-Path $PSScriptRoot '..')).Path
function Invoke-Git([string[]]$Arguments) {
    $output = & git -C $repo @Arguments 2>&1
    if ($LASTEXITCODE -ne 0) { throw "Git command failed: git $($Arguments -join ' ')`n$($output -join "`n")" }
    return @($output | ForEach-Object { [string]$_ })
}

if (-not $Base) {
    $baseCommit = (Invoke-Git @('merge-base', 'main', 'HEAD') | Select-Object -First 1)
    if (-not $baseCommit) { throw 'Could not find the merge base of main and HEAD. Pass -Base <ref>.' }
} else {
    $baseCommit = (Invoke-Git @('rev-parse', '--verify', '--end-of-options', "$Base^{commit}") | Select-Object -First 1)
    if (-not $baseCommit) { throw "Base is not a commit ref: $Base" }
}
$changed = [System.Collections.Generic.HashSet[string]]::new([System.StringComparer]::OrdinalIgnoreCase)
$pathSets = @(
    (Invoke-Git @('-c', 'core.quotepath=false', 'diff', '--name-only', '--diff-filter=ACMRTUXB', $baseCommit, '--')),
    (Invoke-Git @('-c', 'core.quotepath=false', 'diff', '--name-only', '--diff-filter=ACMRTUXB', '--')),
    (Invoke-Git @('-c', 'core.quotepath=false', 'diff', '--cached', '--name-only', '--diff-filter=ACMRTUXB', '--')),
    (Invoke-Git @('-c', 'core.quotepath=false', 'ls-files', '--others', '--exclude-standard'))
)
$untracked = [System.Collections.Generic.HashSet[string]]::new([System.StringComparer]::OrdinalIgnoreCase)
foreach ($path in $pathSets[3]) { if ($path) { [void]$untracked.Add($path) } }
foreach ($set in $pathSets) { foreach ($path in $set) { if ($path) { [void]$changed.Add($path) } } }
Write-Output "[INFO] Review base: $baseCommit"
if ($changed.Count -eq 0) { Write-Output '[INFO] No changed or untracked paths.'; exit 0 }

$candidateCount = 0
foreach ($path in ($changed | Sort-Object)) {
    if ([IO.Path]::GetExtension($path) -ne '.kt') { continue }
    $fullPath = Join-Path $repo $path
    if (-not (Test-Path -LiteralPath $fullPath -PathType Leaf)) { continue }
    $lines = [IO.File]::ReadAllLines($fullPath)
    Write-Output "`n[FILE] $path ($($lines.Count) lines)"
    if ($lines.Count -gt 300) { Write-Output "[LONG FILE] ${path}:1 has $($lines.Count) lines; inspect whether the change adds avoidable complexity."; $candidateCount++ }
    $hunks = Invoke-Git @('--literal-pathspecs', '-c', 'core.quotepath=false', 'diff', '--no-color', '--no-ext-diff', '--no-textconv', '-U3', $baseCommit, '--', $path)
    $ranges = [System.Collections.Generic.List[object]]::new()
    if ($untracked.Contains($path)) { $ranges.Add([pscustomobject]@{ Start = 1; End = $lines.Count }) }
    foreach ($hunk in $hunks) {
        if ($hunk -match '^@@ -\d+(?:,\d+)? \+(\d+)(?:,(\d+))? @@') {
            $start = [Math]::Max(1, [int]$Matches[1])
            $count = if ($Matches[2]) { [int]$Matches[2] } else { 1 }
            $ranges.Add([pscustomobject]@{ Start = $start; End = $start + $count - 1 })
        }
    }
    if ($ranges.Count -eq 0) { continue }
    $depth = 0
    # shortcut: Brace counting is approximate for Kotlin strings/comments; use Detekt or an AST when exact structure matters.
    for ($i = 0; $i -lt $lines.Count; $i++) {
        $line = $lines[$i]
        $lineNumber = $i + 1
        $labels = [System.Collections.Generic.List[string]]::new()
        $nearHunk = @($ranges | Where-Object { $lineNumber -ge $_.Start -and $lineNumber -le $_.End }).Count -gt 0
        if ($nearHunk -and ($line -match '^\s*(//|/\*|\*|\*/)' -or $line -match '\s//\s')) { $labels.Add('COMMENT; verify against code/callers') }
        if ($nearHunk -and ($line -match '\btry\b' -or $line -match '\bcatch\b')) { $labels.Add('TRY/CATCH; assess whether handling is redundant or needed') }
        if ($nearHunk -and $line -match '\b(if|when|for|while)\b' -and $depth -ge 4) { $labels.Add("DEEP BRANCH; nesting depth about $depth") }
        if ($labels.Count -gt 0) {
            Write-Output ("[CANDIDATE] {0}:{1} [{2}]" -f $path, $lineNumber, ($labels -join '; '))
            $candidateCount++
        }
        $opens = ([regex]::Matches($line, '\{')).Count
        $closes = ([regex]::Matches($line, '\}')).Count
        $depth = [Math]::Max(0, $depth + $opens - $closes)
    }
}
Write-Output "`n[INFO] $candidateCount heuristic candidates. Confirm each in context; this script makes no edits."
