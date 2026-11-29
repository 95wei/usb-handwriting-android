param([string]$FontPack)

$ErrorActionPreference = 'Stop'
$project = Split-Path -Parent $PSScriptRoot
if (!$FontPack) { $FontPack = Join-Path $project 'content\1119_1041_奎享完整字库.zip' }
$toolRoot = Join-Path $project 'drafts\android-tools'
$jdk = (Get-ChildItem -LiteralPath $toolRoot -Directory -Filter 'zulu*' | Select-Object -First 1).FullName
$sdk = (Get-ChildItem -LiteralPath "$toolRoot\platform35" -Filter android.jar -File -Recurse | Select-Object -First 1).FullName
$aapt = (Get-ChildItem -LiteralPath "$toolRoot\build35" -Filter aapt2.exe -File -Recurse | Select-Object -First 1).FullName
if (!$jdk -or !$sdk -or !$aapt) { throw 'Android SDK 35 and JDK 17 are required in drafts/android-tools.' }
$buildTools = Split-Path -Parent $aapt
$stage = Join-Path $toolRoot ('build-' + [DateTime]::UtcNow.ToString('yyyyMMdd-HHmmss-fff'))
$out = Join-Path $stage 'classes'
New-Item -ItemType Directory -Path $out -Force | Out-Null

# Keep paths flat and ASCII: Windows AAPT writes backslashes in nested asset entries.
$assets = (New-Item -ItemType Directory -Path (Join-Path $stage 'assets')).FullName
Copy-Item -LiteralPath "$PSScriptRoot\assets\third-party-notices.txt" -Destination $assets
$fontArchive = [IO.Compression.ZipFile]::OpenRead($FontPack)
try {
    $fontEntries = @($fontArchive.Entries | Where-Object { $_.Name -like '*.gfont' } | Sort-Object Name)
    if ($fontEntries.Count -ne 80) { throw 'Expected the complete 80-font library.' }
    $names = for ($i = 0; $i -lt $fontEntries.Count; $i++) {
        $entry = $fontEntries[$i]
        $file = Join-Path $assets ('font-{0:000}.gfont' -f $i)
        [IO.Compression.ZipFileExtensions]::ExtractToFile($entry, $file)
        [IO.Path]::GetFileNameWithoutExtension($entry.Name)
    }
    [IO.File]::WriteAllLines((Join-Path $assets 'fonts-index.txt'), [string[]]$names, [Text.UTF8Encoding]::new($false))
} finally { $fontArchive.Dispose() }

function Run-Tool($file, [string[]]$arguments) {
    & $file @arguments
    if ($LASTEXITCODE -ne 0) { throw "$file exited with $LASTEXITCODE" }
}

function Extract-Entry($archive, $name, $target) {
    $zip = [IO.Compression.ZipFile]::OpenRead($archive)
    try {
        $entry = $zip.GetEntry($name)
        if (!$entry) { throw "Missing $name in $archive" }
        [IO.Compression.ZipFileExtensions]::ExtractToFile($entry, $target)
    } finally { $zip.Dispose() }
}

$usbJar = Join-Path $stage 'usb.jar'
$coreJar = Join-Path $stage 'core.jar'
Extract-Entry "$toolRoot\usb-serial.aar" 'classes.jar' $usbJar
Extract-Entry "$toolRoot\androidx-core.aar" 'classes.jar' $coreJar
$classes = [IO.Compression.ZipFile]::OpenRead($coreJar)
try {
    $packageDir = New-Item -ItemType Directory -Path "$out\androidx\core\graphics" -Force
    foreach ($entry in $classes.Entries) {
        if ($entry.FullName -match '^androidx/core/graphics/PathParser(?:\$[^/]+)?\.class$') {
            [IO.Compression.ZipFileExtensions]::ExtractToFile($entry, (Join-Path $packageDir.FullName $entry.Name))
        }
    }
} finally { $classes.Dispose() }

$source = Get-ChildItem -LiteralPath "$PSScriptRoot\src\main\java" -Filter '*.java' -Recurse |
    Select-Object -ExpandProperty FullName
Run-Tool "$jdk\bin\javac.exe" (@('--release','8','-encoding','UTF-8','-classpath', "$sdk;$out;$usbJar",'-d',$out) + $source)
$checks = Join-Path $stage 'checks'
New-Item -ItemType Directory -Path $checks -Force | Out-Null
$testSources = Get-ChildItem -LiteralPath "$PSScriptRoot\test" -Filter '*.java' -Recurse |
    Select-Object -ExpandProperty FullName
Run-Tool "$jdk\bin\javac.exe" (@('--release','8','-encoding','UTF-8','-classpath',"$out;$sdk;$usbJar",
    '-d',$checks,"$PSScriptRoot\tools\BuildFontCoverage.java") + $testSources)
Run-Tool "$jdk\bin\java.exe" @('-classpath',"$checks;$out",'local.plotter.BuildFontCoverage',$assets)
Run-Tool "$jdk\bin\java.exe" @('-classpath',"$checks;$out",'local.plotter.PlotChecks')
Run-Tool "$jdk\bin\java.exe" @('-classpath',"$checks;$out;$sdk;$usbJar",'local.plotter.SerialChecks',
    "$PSScriptRoot\assets\writing-sample.gcode")
Run-Tool "$jdk\bin\java.exe" @('-classpath',"$checks;$out",'local.plotter.NoteChecks',
    $assets, "$PSScriptRoot\assets\writing-sample.gcode")

$appJar = Join-Path $stage 'app.jar'
Run-Tool "$jdk\bin\jar.exe" @('cf',$appJar,'-C',$out,'.')
Run-Tool "$jdk\bin\java.exe" @('-cp',"$buildTools\lib\d8.jar",'com.android.tools.r8.D8',
    '--release','--min-api','28','--lib',$sdk,'--output',$stage,$appJar,$usbJar)
$unsigned = Join-Path $stage 'unsigned.apk'
$aligned = Join-Path $stage 'aligned.apk'
Push-Location -LiteralPath $project
try {
    $relativeStage = Resolve-Path -Relative $stage
    $compiledResources = Join-Path $relativeStage 'resources.zip'
    Run-Tool $aapt @('compile','--dir','app/res','-o',$compiledResources)
    Run-Tool $aapt @('link','-o',(Join-Path $relativeStage 'unsigned.apk'),
        '--manifest','app/AndroidManifest.xml',
        '-I',(Resolve-Path -Relative $sdk),'-A',(Resolve-Path -Relative $assets),'-0','gfont',$compiledResources)
} finally { Pop-Location }
Run-Tool "$jdk\bin\jar.exe" @('uf',$unsigned,'-C',$stage,'classes.dex')
Push-Location -LiteralPath $stage
try { Run-Tool "$buildTools\zipalign.exe" @('-f','4','unsigned.apk','aligned.apk') } finally { Pop-Location }

$keystore = Join-Path $toolRoot 'local-prototype.p12'
if (!(Test-Path -LiteralPath $keystore)) {
    Run-Tool "$jdk\bin\keytool.exe" @('-genkeypair','-keystore',$keystore,'-storetype','PKCS12',
        '-storepass','android','-keypass','android','-alias','plotter','-keyalg','RSA','-keysize','2048',
        '-validity','10000','-dname','CN=Local Plotter Prototype')
}
$signed = Join-Path $stage 'plotter.apk'
Run-Tool "$jdk\bin\java.exe" @('-jar',"$buildTools\lib\apksigner.jar",'sign','--ks',$keystore,
    '--ks-key-alias','plotter','--ks-pass','pass:android','--out',$signed,$aligned)
Run-Tool "$jdk\bin\java.exe" @('-jar',"$buildTools\lib\apksigner.jar",'verify','--verbose',$signed)
Push-Location -LiteralPath $stage
try { Run-Tool "$buildTools\zipalign.exe" @('-c','4','plotter.apk') } finally { Pop-Location }
$signed
