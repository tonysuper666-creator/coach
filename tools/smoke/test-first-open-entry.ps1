# Replay steps 1-2 against synthetic OCR frames. A click changes the screen only at the expected position.
param([string]$LegacyWorker, [string]$AfterPickerOcr)
$ErrorActionPreference = 'Stop'
. (Join-Path $PSScriptRoot 'Win-Drive.ps1')
$source = Get-Content (Join-Path $PSScriptRoot 'friend-path-worker.ps1') -Encoding UTF8 -Raw
$errors = $null
$ast = [Management.Automation.Language.Parser]::ParseInput($source, [ref]$null, [ref]$errors)
if ($errors) { throw $errors[0] }
$helpers = 'Get-LineBox','Find-Exact','Has','Await-Text','Get-HomeImportLabel','Find-TasteOption',
    'Find-TasteVerdict','Test-TasteExplanation','Complete-FirstTaste','Click-Until-Dialog','Resolve-Step2HomeVerdict',
    'Find-Step2HomeBook','Normalize-Step2Title','Test-Step2Home','Find-OnRow','Get-LineClick','Show-ReaderTop',
    'Find-FirstTasteTry','Get-WindowDpiScale','Find-TasteCardAnchor','Get-TasteCardBox','Select-TasteCardLines','Find-FirstTasteAllow','Get-TasteCardScrollPoint','Find-Step2ReaderBack'
foreach ($name in $helpers) {
    $fn = $ast.Find({param($node) $node -is [Management.Automation.Language.FunctionDefinitionAst] -and $node.Name -eq $name}, $true)
    . ([scriptblock]::Create($fn.Extent.Text))
}
$start = $source.IndexOf('$deadline = (Get-Date).AddSeconds(30)', $source.IndexOf('Set-SmokeMemoryClient $memoryLease'))
$end = $source.IndexOf('    # ③ 翻页', $start)
$steps = [scriptblock]::Create($source.Substring($start, $end - $start))

function Row([string]$text, [int]$y, [int]$x = 160) {
    $word = [pscustomobject]@{ Text = $text; BoundingRect = @{ X = $x; Y = $y; Width = 120; Height = 20 } }
    [pscustomobject]@{ Text = $text; Words = @($word) }
}
function Get-Date { $script:clock = $script:clock.AddSeconds(1); $script:clock }
function Start-Sleep { param($Seconds, $Milliseconds) }
function Scroll-Point { @(400, 350) }
function Get-Rect { @{ L = 0; T = 0; R = 800; B = 600 } }
function Hover {}
function Note {}
function Fail($step, $why) { throw "Step $step - $why" }
function Pass($step, $why) { [void]$script:passes.Add($step) }
function Find-AppWindowByTitle($prefix) { if ($script:view -eq 'picker' -and $prefix -eq $dialogTitle) { return [IntPtr]1 }; [IntPtr]::Zero }
function Find-AppWindowsByTitle($prefix) { return ,@([IntPtr]3) }
function Find-InstalledImportDialog($previousWindows) {
    if ($script:view -eq 'picker') { [pscustomobject]@{ Handle = [IntPtr]4; Title = $dialogTitle } }
}
function Open-Step2ImportMenu($lines,$attempt) {
    if ($route -notin @('installedShelf', 'syncShelf') -or -not (Test-Step2Home $lines)) { throw 'Unexpected import menu' }
    [void]$script:clicks.Add('menu')
    $script:view = 'picker'
}
function Choose-File($title, $book, $ExpectedDialog) {
    if ($InstalledExe -and $ExpectedDialog -ne [IntPtr]4) { throw 'Wrong installed picker handle' }
    if ($script:view -ne 'picker' -or $title -ne $dialogTitle) { return $false }
    $script:view = if ($route -eq '1.1.1') { 'added' } elseif ($fault -in @('stripConsent', 'stripEmpty', 'syncFirstStrip', 'stripOcrCircle')) { 'stripReader' } elseif ($fault -eq 'bannerBack') { 'readerWithBanner' } elseif ($route -ne 'first' -and $fault -ne 'syncFirstTaste') { 'reader' } else {
        switch ($fault) {
            'unavailable' { 'hold' }
            'retryImport' { 'importFailed' }
            'readOnly' { 'readOnly' }
            'offlineThenQuestion' { 'offlineHome' }
            'stuckOnHome' { 'offlineHome' }
            default { 'question' }
        }
    }
    return $true
}
function Get-HudCounter { if ($script:view -in @('reader', 'readerWithBanner')) { @{ Text = '1/8' } } }
function Scroll-At($x,$y,[int]$n) {
    if ($null -ne $script:scrolls) { [void]$script:scrolls.Add("$x,$y,$n") }
    if ($script:view -eq 'question' -and $n -lt 0) { $script:view = 'options' }
    if ($script:view -eq 'explanation' -and $n -lt 0) { $script:view = 'next' }
    if ($script:view -eq 'compactQuestion' -and $n -lt 0 -and $x -ge 170 -and $x -le 630) { $script:view = 'compactOptions' }
    if ($script:view -eq 'compactOcrSelectedNoSubmit' -and $n -lt 0 -and $x -ge 170 -and $x -le 630) { $script:view = 'compactSelected' }
    if ($script:view -eq 'compactExplanation' -and $n -lt 0 -and $x -ge 170 -and $x -le 630) { $script:view = 'compactNext' }
}
function Click-At($x,$y,[scriptblock]$BeforePress) {
    if ($BeforePress -and -not (& $BeforePress)) { return $false }
    [void]$script:clicks.Add("$script:view@$y")
    switch ("$script:view@$y") {
        'home@210' { $script:view = 'picker' }
        'options@250' { $script:view = 'selected' }
        'selected@300' { $script:view = if ($fault -eq 'empty') { 'empty' } else { 'explanation' } }
        'next@300' { $script:view = if ($fault -eq 'noReader') { 'shelf' } else { 'reader' } }
        'reader@70' { $script:view = 'shelf' }
        'stripReader@565' { $script:view = 'compactConsent' }
        'compactConsent@420' { $script:view = if ($fault -eq 'stripOcrCircle') { 'compactOcrQuestion' } else { 'compactQuestion' } }
        'compactOcrQuestion@460' { $script:view = 'compactOcrSelectedNoSubmit' }
        'compactOptions@460' { $script:view = 'compactSelected' }
        'compactSelected@540' { $script:view = if ($fault -eq 'stripEmpty') { 'compactEmpty' } else { 'compactExplanation' } }
        'compactNext@540' { $script:view = 'reader' }
        'readerWithBanner@185' { $script:view = 'shelf' }
        default { throw "Unexpected click at $script:view@$y" }
    }
    return $true
}
function Shot($step,$tag) {
    if ($route -eq 'syncShelf' -and $step -eq 2 -and
        (($fault -eq 'duringConfirm' -and $tag -like 'import-confirm*') -or
         ($fault -ne 'duringConfirm' -and $tag -like 'import-home*'))) { $script:synced = $true }
    $script:Last = @(switch ($script:view) {
        home {
            if ($route -eq 'first' -or ($route -eq 'syncShelf' -and -not $script:synced)) { Row '放进一本书，马上做第一道题。' 60; Row '放 进 一 本 书' 200 }
            elseif ($route -in @('installedShelf', 'syncShelf')) { Row 'LearningCoach' 50; Row '设置' 50 700; Row 'PDF·云端书架·点击下载阅读' 120 }
            elseif ($route -eq 'existing') { Row '上次停在第 2 页' 60; Row '导入文件' 200 }
            elseif ($route -eq '1.1.1') { Row '书架' 60; Row '上传教材' 200 }
            else { Row '为一门课备考' 60; Row '导入文件' 200 }
        }
        added { Row '教材已加入书架' 120; Row '先读' 200 }
        offlineHome {
            foreach ($text in $offlineHomeText) { Row $text 100 }
            if ($fault -eq 'offlineThenQuestion') { $script:view = 'loading' }
        }
        loading { Row '正在用开头几章出第一道题，大约 1 分钟。' 100; $script:view = 'question' }
        question { Row '选一个答案。做完就能看到讲解。' 60; Row '题干' 160 }
        options { Row '选项甲' 180; Row '选项乙' 240; Row '看讲解' 290 }
        selected { Row '● 选项乙' 240; Row '看讲解' 290 }
        explanation { Row '这题选的是另一项。' 80; Row '水冷却到冰点会凝固。' 120 }
        next { Row '开始读这本书' 290 }
        empty { Row '对了。' 80; Row '开始读这本书' 290; Row '设置' 350 }
        stripReader {
            Row '底层正文第一行：本段讨论均衡价格。' 200 20
            Row '底层正文第二行：不要把这行当讲解。' 280 20
            Row '想先试一道开胃题吗？' 555 32
            Row '来一道' 555 540
            Row '不再提示' 555 660
        }
        compactConsent {
            Row '底层正文：不要误点左边正文。' 360 20
            Row '上方阅读器正文：不要误点。' 180 340
            Row '测试教材' 270 190
            Row '×' 270 500
            Row '这本书还没开启讲解许可。允许后只发送开头几小节用来出题。' 330 340
            Row '允许这本书讲解' 410 340
            Row '先翻开这本书' 480 340
        }
        compactQuestion {
            Row '底层正文选项干扰行' 400 20
            Row '测试教材' 260 190
            Row '选一个答案。做完就能看到讲解。' 320 340
            Row '题干' 390 210
        }
        compactOcrQuestion {
            Row '底层正文选项干扰行' 420 20
            Row '测试教材' 260 190
            Row '选一个答案。做完就能看到讲解。' 320 340
            Row '题干陈述句。' 380 210
            Row '。选项甲' 450 210
        }
        compactOcrSelectedNoSubmit {
            Row '底层正文不是选项' 420 20
            Row '选一个答案。做完就能看到讲解。' 320 340
            Row '·选项甲' 450 210
        }
        compactOptions {
            Row '底层正文不是选项' 420 20
            Row '选项甲' 380 210
            Row '选项乙' 450 210
            Row '看讲解' 530 340
        }
        compactSelected {
            Row '底层正文不是选项' 420 20
            Row '● 选项乙' 450 210
            Row '看讲解' 530 340
        }
        compactExplanation {
            Row '底层正文不是讲解' 420 20
            Row '测试教材' 270 190
            Row '对了。' 340 340
            Row '水冷却到冰点会凝固。' 410 210
        }
        compactNext {
            Row '底层正文不是讲解' 420 20
            Row '开始读这本书' 530 340
        }
        compactEmpty {
            Row '底层正文不应被当成讲解' 420 20
            Row '上方正文不应被当成讲解' 180 340
            Row '对了。' 340 340
            Row '开始读这本书' 530 340
        }
        hold { Row '再 试 一 次' 120 }
        importFailed { Row '再放一次' 200 }
        readOnly { Row '先翻开这本书' 200 }
        reader { Row '书架' 60; Row '目录' 60 300 }
        readerWithBanner {
            Row '正在读取教材 · 第 620 / 620 页' 60 60
            Row '书架' 175 60
            Row '目录' 175 200
            Row '书架' 310 60
        }
        shelf {
            Row 'LearningCoach' 50; Row '设置' 50 700
            if ($fault -eq 'wrongBook') { Row '另一份教材' 130 } else { Row $BookTitle 130 }
            Row '读到第 1 页' 180
        }
    })
    return $script:Last
}

function Replay($route, $fault, $expectedFailure, [switch]$Installed) {
    $InstalledExe = if ($Installed) { 'LearningCoach.exe' }
    $BookTitle = '测试教材'
    $dialogTitle = if ($route -eq '1.1.1' -or ($Installed -and $route -eq 'installedShelf')) { '上传教材' } else { '导入文件' }
    $script:clock = [datetime]::UtcNow
    $script:view = 'home'
    $script:synced = $false
    $script:clicks = New-Object Collections.ArrayList
    $script:scrolls = New-Object Collections.ArrayList
    $script:passes = New-Object Collections.ArrayList
    $failure = ''
    try { & $steps } catch { $failure = $_.Exception.Message }
    if ($expectedFailure) {
        if ($failure -notlike "*$expectedFailure*" -or ($script:passes -join ',') -ne '1') { throw "$route/$fault : $failure (view=$script:view clicks=$script:clicks)" }
    } else {
        if ($failure -or ($script:passes -join ',') -ne '1,2') { throw "$route/$fault : $failure (view=$script:view clicks=$script:clicks)" }
        $expected = if ($fault -eq 'stripConsent') { 'home@210,stripReader@565,compactConsent@420,compactOptions@460,compactSelected@540,compactNext@540,reader@70' }
            elseif ($fault -eq 'stripOcrCircle') { 'home@210,stripReader@565,compactConsent@420,compactOcrQuestion@460,compactSelected@540,compactNext@540,reader@70' }
            elseif ($fault -eq 'syncFirstStrip') { 'menu,stripReader@565,compactConsent@420,compactOptions@460,compactSelected@540,compactNext@540,reader@70' }
            elseif ($fault -eq 'bannerBack') { 'home@210,readerWithBanner@185' }
            elseif ($fault -eq 'syncFirstTaste') { 'menu,options@250,selected@300,next@300,reader@70' }
            elseif ($route -eq 'first') { 'home@210,options@250,selected@300,next@300,reader@70' }
            elseif ($route -eq '1.1.1') { 'home@210' }
            elseif ($route -in @('installedShelf', 'syncShelf')) { 'menu,reader@70' }
            else { 'home@210,reader@70' }
        if (($script:clicks -join ',') -ne $expected) { throw "$route wrong clicks: $script:clicks" }
        if ($fault -in @('stripConsent', 'stripOcrCircle', 'syncFirstStrip')) {
            if ($script:scrolls.Count -lt 2) { throw "$route/$fault expected compact scrolls, got $($script:scrolls.Count)" }
            foreach ($sc in $script:scrolls) {
                $sx = [int](($sc -split ',')[0])
                if ($sx -lt 170 -or $sx -gt 630) { throw "$route/$fault scroll outside centered compact card: $sc" }
            }
        }
    }
    "PASS $route $fault (installed=$([bool]$Installed))"
}
$offlineHomeText = @('放进一本书，马上做第一道题。', '现在没联网。书可以先放进来；出题和讲解要联网，连上后点再试一次。', '放进一本书')
if ($AfterPickerOcr) { $offlineHomeText = Get-Content -LiteralPath $AfterPickerOcr -Encoding UTF8 }
Replay first '' ''
Replay first '' '' -Installed
Replay installedShelf '' '' -Installed
Replay syncShelf '' '' -Installed
Replay syncShelf duringConfirm '' -Installed
Replay syncShelf syncFirstTaste '' -Installed
Replay first wrongBook '没有在首页确认目标书名和同卡进度' -Installed
Replay existing '' ''
Replay legacyImport '' ''
Replay first offlineThenQuestion ''
Replay first stuckOnHome '240 秒仍在空书架'
Replay first unavailable '出现「再试一次」按钮'
Replay first retryImport '出现「再放一次」按钮'
Replay first readOnly '出现「先翻开这本书」按钮'
Replay first empty '未同时验证'
Replay first noReader '未确认阅读器'
Replay first stripConsent ''
Replay first stripOcrCircle ''
Replay syncShelf syncFirstStrip '' -Installed
Replay first stripEmpty '未同时验证'
Replay existing bannerBack ''
if (Get-HomeImportLabel @((Row '放进一本书，马上做第一道题。' 60))) { throw 'Heading matched the button' }
if (Get-HomeImportLabel @((Row '登录 LearningCoach' 60))) { throw 'Login matched the home screen' }
if ((Find-TasteOption @((Row '选一个答案' 60), (Row '○ 最先显示的选项' 240)) $null).Y -ne 250) { throw 'Missing marked option' }
if ((Find-TasteOption @((Row '选一个答案。做完就能看到讲解。' 60), (Row '题干句尾带句号。' 140), (Row '。OCR空心圆无空格' 240)) $null).Y -ne 250) { throw 'Missing OCR period-circle option without submit' }
if ((Find-TasteOption @((Row '选一个答案' 60), (Row '。 OCR空心圆带空格' 260)) $null).Y -ne 270) { throw 'Missing spaced OCR period-circle option' }
if ($null -ne (Find-TasteOption @((Row '选一个答案。做完就能看到讲解。' 60), (Row '题干陈述句。' 140)) $null)) { throw 'Trailing period in stem falsely matched option' }

# Compact card bounds & scroll/OCR isolation on wide windows (post-#798 bottom-center docked layout)
$origGetRect = ${function:Get-Rect}
$origGetScale = ${function:Get-WindowDpiScale}
try {
    function Get-Rect { @{ L = 0; T = 0; R = 1600; B = 1000 } }
    # Full-width bottom strip spans window width at bottom edge
    $stripBox = Get-TasteCardBox @((Row '想先试一道开胃题吗？' 955 36), (Row '来一道' 955 1380)) $false
    if (-not $stripBox -or $stripBox.X1 -ne 0 -or $stripBox.X2 -ne 1600 -or $stripBox.Y1 -lt 880 -or $stripBox.Y2 -ne 1000) {
        throw "Unexpected bottom strip bounds: $($stripBox | ConvertTo-Json -Compress)"
    }
    # Legacy right-corner anchor is no longer accepted as a compact card
    if ($null -ne (Get-TasteCardBox @((Row '选一个答案' 720 1320)) $false)) {
        throw 'Legacy right-corner anchor falsely accepted after #798'
    }

    # Docked bottom-center compact card at 100% DPI (buttons near bottom edge y=965..985)
    $dockedAskLines = @(
        (Row '阅读器上方正文：对了。不要被这行干扰。' 540 740),
        (Row '阅读器上方正文选项干扰行' 610 740),
        (Row '测试教材' 645 590),
        (Row '×' 645 890),
        (Row '选一个答案。做完就能看到讲解。' 690 740),
        (Row '卡片选项甲' 770 620),
        (Row '看讲解' 965 740)
    )
    $dockedCard = Get-TasteCardBox $dockedAskLines $false
    if (-not $dockedCard -or $dockedCard.X1 -lt 540 -or $dockedCard.X2 -gt 1060 -or $dockedCard.Y1 -le 620 -or $dockedCard.Y2 -ne 1000) {
        throw "Unexpected docked center card bounds: $($dockedCard | ConvertTo-Json -Compress)"
    }
    $dockedSelected = Select-TasteCardLines $dockedAskLines $dockedCard
    if ((($dockedSelected | ForEach-Object Text) -join '|') -match '阅读器上方正文') {
        throw "Docked center card leaked reader prose above card: $(($dockedSelected | ForEach-Object Text) -join '|')"
    }
    $dockedSubmit = Find-Exact $dockedSelected '看讲解'
    if (-not $dockedSubmit -or $dockedSubmit.Y -ne 975) { throw 'Docked center submit button clipped near bottom edge' }
    $dockedOpt = Find-TasteOption $dockedSelected $dockedSubmit $dockedCard
    if (-not $dockedOpt -or $dockedOpt.Y1 -ne 770) { throw 'Docked center option missed' }
    $dockedScroll = Get-TasteCardScrollPoint $dockedSelected $dockedCard
    if ($dockedScroll[0] -lt $dockedCard.X1 -or $dockedScroll[0] -gt $dockedCard.X2 -or $dockedScroll[1] -lt $dockedCard.Y1 -or $dockedScroll[1] -gt $dockedCard.Y2) {
        throw "Docked center scroll point escaped card: $($dockedScroll -join ',')"
    }
    $readerNoiseOpt = @((Row '选一个答案' 690 740), (Row '底层侧边正文行' 770 80), (Row '看讲解' 965 740))
    if ($null -ne (Find-TasteOption $readerNoiseOpt $dockedSubmit $dockedCard)) { throw 'Reader prose outside compact card matched option' }

    # Real TON-1990 1360x840 150%-DPI geometry: card x≈335..1025, wide reader prose (74..959) above, '。' options before submit scrolls in
    function Get-Rect { @{ L = 0; T = 0; R = 1360; B = 840 } }
    function Get-WindowDpiScale { 1.5 }
    function SpanRow([string]$text, [int]$x1, [int]$y1, [int]$x2, [int]$y2) {
        $word = [pscustomobject]@{ Text = $text; BoundingRect = @{ X = $x1; Y = $y1; Width = ($x2 - $x1); Height = ($y2 - $y1) } }
        [pscustomobject]@{ Text = $text; Words = @($word) }
    }
    $ton1990Lines = @(
        (SpanRow '阅读器宽行正文横跨左半屏与中心不应混入卡片' 74 354 959 380),
        (SpanRow '测试教材' 361 329 469 353),
        (SpanRow '选一个答案。做完就能看到讲解。' 496 401 850 424),
        (SpanRow '题干正文' 384 481 933 509),
        (SpanRow '。第一项可点选项' 385 545 690 567),
        (SpanRow '。第二项可点选项' 385 608 762 631)
    )
    $BookTitle = '测试教材'
    $ton1990Box = Get-TasteCardBox $ton1990Lines $false
    if (-not $ton1990Box -or $ton1990Box.X1 -gt 340 -or $ton1990Box.X2 -lt 1020 -or $ton1990Box.Y2 -ne 840) {
        throw "Unexpected TON-1990 1360x840 card box: $($ton1990Box | ConvertTo-Json -Compress)"
    }
    $ton1990Scoped = Select-TasteCardLines $ton1990Lines $ton1990Box
    if ((($ton1990Scoped | ForEach-Object Text) -join '|') -match '阅读器宽行正文') {
        throw 'Wide reader line overlapping card center X leaked into Select-TasteCardLines'
    }
    $ton1990Opt = Find-TasteOption $ton1990Scoped $null $ton1990Box
    if (-not $ton1990Opt -or $ton1990Opt.Y1 -ne 545) {
        throw "TON-1990 1360x840 '。' option missed: $($ton1990Opt | ConvertTo-Json -Compress)"
    }

    # Docked bottom-center compact card at 150% DPI on 1600x1000 wide window
    function Get-Rect { @{ L = 0; T = 0; R = 1600; B = 1000 } }
    function Get-WindowDpiScale { 1.5 }
    $hidpiConsentLines = @(
        (Row '阅读器上方正文：不要点进正文' 620 740),
        (Row '这本书还没开启讲解许可。允许后只发送开头几小节用来出题。' 720 740),
        (Row '允许这本书讲解' 860 740),
        (Row '先翻开这本书' 955 740)
    )
    $hidpiConsentBox = Get-TasteCardBox $hidpiConsentLines $false
    if (-not $hidpiConsentBox -or $hidpiConsentBox.X1 -lt 420 -or $hidpiConsentBox.X2 -gt 1180 -or $hidpiConsentBox.Y1 -le 640 -or $hidpiConsentBox.Y2 -ne 1000) {
        throw "Unexpected 150% DPI consent box: $($hidpiConsentBox | ConvertTo-Json -Compress)"
    }
    $hidpiConsentCardLines = Select-TasteCardLines $hidpiConsentLines $hidpiConsentBox
    if ((($hidpiConsentCardLines | ForEach-Object Text) -join '|') -match '阅读器上方正文') {
        throw '150% DPI consent box leaked reader prose above card'
    }
    $hidpiAllow = Find-FirstTasteAllow $hidpiConsentCardLines
    if (-not $hidpiAllow -or $hidpiAllow.Y -ne 870) { throw '150% DPI allow button missed' }

    # Scrolled 150% DPI card where top hint scrolled off-screen (only bottom submit visible)
    $hidpiScrolledLines = @(
        (Row '阅读器正文：不要误判成选项' 340 740),
        (Row '阅读器侧边正文' 700 120),
        (Row '卡片滚动后选项' 760 520),
        (Row '看讲解' 965 740)
    )
    $hidpiScrolledBox = Get-TasteCardBox $hidpiScrolledLines $false
    if (-not $hidpiScrolledBox -or $hidpiScrolledBox.X1 -lt 420 -or $hidpiScrolledBox.X2 -gt 1180 -or $hidpiScrolledBox.Y1 -lt 430 -or $hidpiScrolledBox.Y2 -ne 1000) {
        throw "Unexpected 150% DPI scrolled box: $($hidpiScrolledBox | ConvertTo-Json -Compress)"
    }
    $hidpiScrolledCardLines = Select-TasteCardLines $hidpiScrolledLines $hidpiScrolledBox
    $hidpiScrolledSubmit = Find-Exact $hidpiScrolledCardLines '看讲解'
    $hidpiScrolledOpt = Find-TasteOption $hidpiScrolledCardLines $hidpiScrolledSubmit $hidpiScrolledBox
    if (-not $hidpiScrolledOpt -or $hidpiScrolledOpt.Y1 -ne 760) { throw '150% DPI scrolled card option missed' }
    $hidpiScrolledPt = Get-TasteCardScrollPoint $hidpiScrolledCardLines $hidpiScrolledBox
    if ($hidpiScrolledPt[0] -lt $hidpiScrolledBox.X1 -or $hidpiScrolledPt[0] -gt $hidpiScrolledBox.X2 -or $hidpiScrolledPt[1] -lt $hidpiScrolledBox.Y1 -or $hidpiScrolledPt[1] -gt $hidpiScrolledBox.Y2) {
        throw "150% DPI scrolled scroll point escaped card: $($hidpiScrolledPt -join ',')"
    }

    # 150% DPI explanation verification with reader prose directly above and beside centered card
    $hidpiExplLines = @(
        (Row '上方阅读器正文不应被当成讲解' 580 740),
        (Row '左侧阅读器正文不应被当成讲解' 760 120),
        (Row '右侧阅读器正文不应被当成讲解' 760 1350),
        (Row '这题选的是另一项。' 690 740),
        (Row '开始读这本书' 965 740)
    )
    $hidpiExplBox = Get-TasteCardBox $hidpiExplLines $false
    if (-not $hidpiExplBox -or $hidpiExplBox.Y1 -le 600 -or $hidpiExplBox.Y2 -ne 1000) {
        throw "Unexpected 150% DPI explanation box: $($hidpiExplBox | ConvertTo-Json -Compress)"
    }
    $hidpiExplCardLines = Select-TasteCardLines $hidpiExplLines $hidpiExplBox
    $hidpiVerdict = Find-TasteVerdict $hidpiExplCardLines
    $hidpiDoneBtn = Find-Exact $hidpiExplCardLines '开始读这本书'
    if (-not $hidpiDoneBtn -or $hidpiDoneBtn.Y -ne 975) { throw '150% DPI continue button missed near bottom' }
    if (Test-TasteExplanation $hidpiExplCardLines $hidpiVerdict $hidpiDoneBtn $hidpiExplBox) {
        throw '150% DPI explanation matched reader prose above/beside docked card'
    }
    $hidpiValidExplLines = $hidpiExplLines + @((Row '卡片内的讲解正文。' 790 740))
    $hidpiValidCardLines = Select-TasteCardLines $hidpiValidExplLines $hidpiExplBox
    if (-not (Test-TasteExplanation $hidpiValidCardLines $hidpiVerdict $hidpiDoneBtn $hidpiExplBox)) {
        throw 'Valid 150% DPI docked explanation rejected'
    }
} finally {
    Set-Item Function:\Get-Rect $origGetRect
    Set-Item Function:\Get-WindowDpiScale $origGetScale
}

# Step 2 reader back button under import progress banner
$bannerBackLines = @(
    (Row '正在读取教材 · 第 620 / 620 页' 60 60),
    (Row '书架' 175 60),
    (Row '目录' 175 200),
    (Row '书架' 310 60)
)
$bannerHit = Find-Step2ReaderBack $bannerBackLines 800 600
if (-not $bannerHit -or $bannerHit.Y -ne 185) { throw "Expected banner-shifted back at Y=185, got $($bannerHit.Y)" }
$proseUnderBanner = @(
    (Row '正在读取教材' 60 60),
    (Row '把书放回书架后继续阅读' 175 60)
)
if ($null -ne (Find-Step2ReaderBack $proseUnderBanner 800 600)) { throw 'Accepted body prose containing 书架 without toolbar' }
$noBannerBodyBack = @((Row '书架' 180 60), (Row '目录' 180 200))
if ($null -ne (Find-Step2ReaderBack $noBannerBodyBack 800 600)) { throw 'Accepted body 书架 without import banner' }
$farBelowBannerBack = @((Row '正在读取教材 · 第 620 / 620 页' 60 60), (Row '书架' 310 60), (Row '目录' 310 200))
if ($null -ne (Find-Step2ReaderBack $farBelowBannerBack 800 600)) { throw 'Accepted body 书架 far below import banner' }
$curlyQuoteBackLines = @((Row '“书架' 68 22), (Row '目录' 69 108))
$curlyQuoteHit = Find-Step2ReaderBack $curlyQuoteBackLines 800 600
if (-not $curlyQuoteHit -or $curlyQuoteHit.X -ne 82 -or $curlyQuoteHit.Y -ne 78) { throw "Expected curly-quote back at (82,78), got ($($curlyQuoteHit.X),$($curlyQuoteHit.Y))" }
if ($null -ne (Find-Step2ReaderBack @((Row '“书架' 68 22)) 800 600)) { throw 'Accepted curly-quote 书架 without toolbar peer' }
$proseWithPeer = @((Row '正在读取教材' 60 60), (Row '把书放回书架后继续阅读' 175 60), (Row '目录' 175 200))
if ($null -ne (Find-Step2ReaderBack $proseWithPeer 800 600)) { throw 'Accepted body prose containing 书架 even with peer on row' }

# Show-ReaderTop shares toolbar detection and skips prose containing 书架 to hover below the banner
$origHover = ${function:Hover}
$origShot = ${function:Shot}
try {
    $script:hoverYs = New-Object Collections.ArrayList
    $script:topCalls = 0
    function Hover($x, $y) { [void]$script:hoverYs.Add($y) }
    function Shot($step, $tag) {
        $script:topCalls++
        if ($script:topCalls -eq 1) { return , $proseUnderBanner }
        return , $bannerBackLines
    }
    $topResult = Show-ReaderTop 2 'toolbar-check' 3
    if (-not $topResult -or $script:topCalls -ne 2 -or $script:hoverYs.Count -ne 2 -or $script:hoverYs[1] -le 80) {
        throw "Show-ReaderTop failed to skip prose and hover below banner: calls=$($script:topCalls) ys=$($script:hoverYs -join ',')"
    }
} finally {
    Set-Item Function:\Hover $origHover
    Set-Item Function:\Shot $origShot
}
'PASS heading-only, login, marked option, compact-card, banner-back'


# The 1.1.1 queue supplies its own worker with the old upload dialog and shelf confirmation.
if ($LegacyWorker) {
    $old = Get-Content -LiteralPath $LegacyWorker -Encoding UTF8 -Raw
    $start = $old.IndexOf('$m = Await-Text 1 ''start''')
    $end = $old.IndexOf('    # ③ 翻页', $start)
    $steps = [scriptblock]::Create($old.Substring($start, $end - $start))
    $oldAst = [Management.Automation.Language.Parser]::ParseInput($old, [ref]$null, [ref]$errors)
    if ($errors) { throw $errors[0] }
    foreach ($name in 'Click-Label','Click-Until-Dialog') {
        $fn = $oldAst.Find({param($node) $node -is [Management.Automation.Language.FunctionDefinitionAst] -and $node.Name -eq $name}, $true)
        if ($fn) { . ([scriptblock]::Create($fn.Extent.Text)) }
    }
    Replay '1.1.1' '' ''
}
