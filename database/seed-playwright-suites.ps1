# PowerShell 7. Configure the PostgreSQL connection through the PG* environment variables.
[CmdletBinding()]
param(
    [string]$AutomationRoot = 'D:/noesis-automation-playwright',
    [string]$Database = 'noesis_testing',
    [string]$OwnerUsername = 'shivanshu_dev',
    [switch]$Replace
)

$ErrorActionPreference = 'Stop'
$catalogRoot = (Resolve-Path -LiteralPath $AutomationRoot).Path
$plans = Join-Path $catalogRoot 'yaml-tests'
$basePlan = Get-Content -LiteralPath (Join-Path $plans 'run-plan.json') -Raw | ConvertFrom-Json -AsHashtable
$intakePlan = Get-Content -LiteralPath (Join-Path $plans 'run-plan-intake.json') -Raw | ConvertFrom-Json -AsHashtable

function Get-OrderedFiles($ScriptIds, [switch]$UseIntakeOverrides) {
    $completed = [Collections.Generic.HashSet[string]]::new()
    $visiting = [Collections.Generic.HashSet[string]]::new()
    $files = [Collections.Generic.List[string]]::new()
    function Visit([string]$Id) {
        if ($completed.Contains($Id)) { return }
        $script = $basePlan.scripts[$Id]
        if (!$script) { throw "Scenario '$Id' is missing from the Playwright run plan." }
        if (!$visiting.Add($Id)) { throw "Dependency cycle at '$Id' in the Playwright run plan." }
        $dependencies = $script.after
        if ($UseIntakeOverrides -and $intakePlan.scripts[$Id]?.Contains('after')) {
            $dependencies = $intakePlan.scripts[$Id].after
        }
        foreach ($dependency in $dependencies) { Visit $dependency }
        $relative = $script.file.Replace('\', '/')
        if ($relative -notmatch '^yaml-tests/noesis-st-scripts/[^:]+\.ya?ml$' -or
            $relative.Split('/') -contains '..' -or
            !(Test-Path -LiteralPath (Join-Path $catalogRoot $relative) -PathType Leaf)) {
            throw "Missing or invalid scenario path for '$Id'."
        }
        $files.Add($relative)
        $null = $visiting.Remove($Id)
        $null = $completed.Add($Id)
    }
    foreach ($id in $ScriptIds) { Visit $id }
    return $files.ToArray()
}

$configuration = $basePlan.scripts.Keys | Where-Object { $basePlan.scripts[$_].group -eq 'cfg' }
$intake = $basePlan.scripts.Keys | Where-Object { $basePlan.scripts[$_].group -eq 'int' }
$passport = $basePlan.scripts.Keys | Where-Object { $basePlan.scripts[$_].group -eq 'plt' }
$manual = $intake | Where-Object { $_ -like 'INT-MAN-*' }
$review = $intake | Where-Object { $_ -match '^INT-REV-(01|02|03|04|05|06|09)_' }

$suites = @(
    @{ name = 'Sign-in Smoke'; description = 'Verify Passport and Intake sign-in and navigation.'; tags = @('smoke', 'access'); files = @(Get-OrderedFiles @('PLT-AUTH-01_sign-in-out', 'INT-AUTH-01_login-redirect')) }
    @{ name = 'Passport and Access Regression'; description = 'Cover sign-in, My Account, applications, roles, sessions, and platform logs.'; tags = @('passport', 'access'); files = @(Get-OrderedFiles $passport) }
    @{ name = 'Configuration Regression'; description = 'Run the configuration plan, including its setup and cross-module prerequisites.'; tags = @('config', 'regression'); files = @(Get-OrderedFiles $configuration) }
    @{ name = 'Intake Regression'; description = 'Run the Intake plan from setup and upload to review, outputs, and cleanup.'; tags = @('intake', 'regression'); files = @(Get-OrderedFiles $intake -UseIntakeOverrides) }
    @{ name = 'Manual Intake and Processing'; description = 'Cover manual case tabs, full entry, processing, and interim reporting with plan prerequisites.'; tags = @('intake', 'manual'); files = @(Get-OrderedFiles $manual -UseIntakeOverrides) }
    @{ name = 'Intake Review and Encoding'; description = 'Cover review edits, encoding, redaction, traceability, attachments, and review states.'; tags = @('intake', 'review'); files = @(Get-OrderedFiles $review -UseIntakeOverrides) }
)
if (@($suites | Where-Object { !$_.files.Count }).Count) { throw 'One or more suite plans were empty.' }

$payload = (ConvertTo-Json -InputObject @{ suites = $suites; owner = $OwnerUsername } -Depth 8 -Compress).Replace("'", "''")
$replacement = if ($Replace) {
@'
DO $$ BEGIN
    IF EXISTS (SELECT 1 FROM scheduled_runs WHERE is_active AND suite_id IS NOT NULL) THEN
        RAISE EXCEPTION 'Disable active suite schedules before replacing their suites';
    END IF;
END $$;
DELETE FROM test_suites;
'@
} else { '' }

$sql = @"
SET standard_conforming_strings=on;
LOCK TABLE test_suites, suite_scripts IN SHARE ROW EXCLUSIVE MODE;
CREATE TEMP TABLE suite_seed ON COMMIT DROP AS
SELECT item->>'name' AS name, item->>'description' AS description,
       item->'tags' AS tags, item->'files' AS files, input.doc->>'owner' AS owner
FROM (SELECT '$payload'::jsonb AS doc) input
CROSS JOIN LATERAL jsonb_array_elements(input.doc->'suites') AS item;

DO `$ddl`$
DECLARE missing text;
BEGIN
    SELECT file.path INTO missing FROM suite_seed
    CROSS JOIN LATERAL jsonb_array_elements_text(suite_seed.files) file(path)
    WHERE (SELECT count(*) FROM scripts s WHERE s.file_path=file.path AND s.is_active) <> 1
    LIMIT 1;
    IF missing IS NOT NULL THEN
        RAISE EXCEPTION 'Sync the Playwright catalog before seeding. Expected one active script for %', missing;
    END IF;
END `$ddl`$;

$replacement
WITH created AS (
    INSERT INTO test_suites(name, description, tags, created_by)
    SELECT seed.name, seed.description, seed.tags, u.id
    FROM suite_seed seed LEFT JOIN users u ON u.username=seed.owner
    ON CONFLICT(name) DO NOTHING RETURNING id,name
)
INSERT INTO suite_scripts(suite_id,script_id,execution_order)
SELECT created.id,s.id,entry.position
FROM created JOIN suite_seed seed ON seed.name=created.name
CROSS JOIN LATERAL jsonb_array_elements_text(seed.files) WITH ORDINALITY entry(path,position)
JOIN scripts s ON s.file_path=entry.path AND s.is_active;

SELECT t.name, count(ss.script_id) AS scenarios
FROM test_suites t JOIN suite_seed seed ON seed.name=t.name
JOIN suite_scripts ss ON ss.suite_id=t.id
GROUP BY t.name ORDER BY t.name;
"@

$seedFile = New-TemporaryFile
try {
    Set-Content -LiteralPath $seedFile.FullName -Encoding utf8 -Value $sql
    & psql -X -d $Database -v ON_ERROR_STOP=1 --single-transaction -f $seedFile.FullName
    if ($LASTEXITCODE) { throw 'Suite seeding failed. PostgreSQL rolled back the transaction.' }
} finally {
    Remove-Item -LiteralPath $seedFile.FullName
}
