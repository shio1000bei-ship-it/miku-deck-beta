# MIKU Deck Beta

Package ID: `com.mikudeck.beta`（安定版 `com.mikudeck.v2` と共存可能）

汎用音楽アプリ対応の Android DAP 用ミュージックホームランチャー（ベータ版）です。

## ビルド＆インストール手順

1. このフォルダの中身（`app` / `.github` / `README.md`）を GitHub の `main` ブランチへプッシュします。
2. GitHub の **Actions** タブで自動ビルド完了後、Artifacts の `MikuDeckBeta-apk` をダウンロードして解凍します。
3. PowerShell で DAP にインストールします：
   - `adb devices`
   - `adb install "解凍したMikuDeckBeta.apkのパス"`

## 初回起動後（背景 0.5 秒長押し → SETTINGS）
- 通知アクセス：許可（再生中アプリの曲名・アーティスト・ジャケット色連携）
- マイク権限：許可（実音声スペクトラム＆カーソル連動）
- Bluetooth権限：許可（LDAC / aptX HD 等のコーデック表示）
- ホームアプリに設定：デフォルトのホームランチャーへ設定
- ダブルタップで開くアプリ：背景ダブルタップで起動する音楽アプリを選択（未設定時は再生中アプリを起動）
- カーソル連動モード：`BEAT`（キック・ベース直接連動）/ `BPM`（自動BPM同期）を切替

## 操作ジェスチャー
- 背景ダブルタップ：設定した音楽アプリを起動
- 背景 0.5 秒長押し：SETTINGS を開く
- 上スワイプ：APPS 一覧を開く
- 下スワイプ：通知パネルを開く
- コントロール横スライド：シーク操作
