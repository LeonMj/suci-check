# SUCI Check

正體中文 | [English](README.en.md)

檢查手機裡的 SIM 卡或 eSIM：連上 5G SA 時，它會不會把用戶識別碼（IMSI）加密成 SUCI。

Android App，透過 [Shizuku](https://shizuku.rikka.app/) 讀卡。只送讀取指令，不改卡片上任何東西。

## 為什麼要這個

5G SA 的用戶識別隱私（SUCI）要 SIM 卡配合：卡上要有 5G 專用的檔案和電信業者的公鑰。電信業者換發「5G SA 卡」之後，手機畫面上看不出拿到的是哪一種卡；所在地還沒有 SA 訊號時，新舊卡都連不上，也分不出來。

這個 App 直接讀卡片，幾秒鐘就知道這張卡有沒有 SUCI 加密需要的東西。

## 它讀什麼

依 3GPP TS 31.102，在 USIM 應用程式底下讀這幾樣：

| 項目 | 位置 | 用途 |
|---|---|---|
| USIM 服務表 | EF_UST（6F38） | 服務 122–125 有沒有開 |
| 5G 資料夾 | DF_5GS（5FC0） | 存不存在 |
| Routing Indicator | EF_Routing_Indicator（4F0A） | 顯示用 |
| SUCI 計算資料 | EF_SUCI_Calc_Info（4F07） | 保護方案的優先順序、有沒有公鑰 |
| GET IDENTITY 指令 | `80 78 00 01 00` | 請卡片算一次 SUCI，看它實際用哪個保護方案 |

GET IDENTITY 只在卡片宣告了服務 124 和 125 時才送。

## 怎麼判斷

| 結果 | 條件 |
|---|---|
| 支援 SUCI 加密，由 SIM 卡計算 | 服務 124、125 都開，GET IDENTITY 回的保護方案是 Profile A 或 Profile B，而且方案輸出的長度、格式對得上（Profile A 至少 41 位元組；Profile B 至少 42 位元組，02 或 03 開頭） |
| 支援 SUCI 加密，由手機計算 | 服務 124 開、125 沒開，EF_SUCI_Calc_Info 第一順位的方案是 Profile A 或 Profile B，指到的公鑰存在、長度和格式跟方案對得上 |
| 不支援 SUCI 加密 | 服務 124 沒開；或保護方案是 null scheme；或列了方案卻沒放公鑰（TS 33.501 6.12.2：這時手機用 null scheme） |
| 無法判斷 | 該讀的檔案讀不到；GET IDENTITY 失敗；服務 125 開、124 沒開（服務表矛盾）；方案不是 null、Profile A、Profile B；方案輸出或公鑰跟方案對不上 |

檔案照選取回應裡的檔案大小分段讀，每段最多 255 位元組；卡片沒給大小才一次讀到底。

Shizuku 是 root 時，讀卡服務會先把自己降成 shell 身分（uid 2000）再讀。讀卡用不著 root。

「不支援」的意思是：這張卡在 5G SA 上只能用 null scheme，IMSI 不會加密。

## 限制

- 只檢查 SIM 卡本身。能不能連上 5G SA，還要看電信業者的網路和資費方案。
- eSIM 只讀得到目前啟用的那一個 profile。
- 「由手機計算」的卡，手機也要支援那個保護方案才會加密，這裡看不出手機支不支援。

## 安全與隱私

- 有權限的那一段（`CardReaderService`）只放行 SELECT、READ BINARY、READ RECORD、GET RESPONSE，以及要求 SUCI 的 GET IDENTITY。寫入、PIN 驗證、鑑權、管理類指令一律擋掉。
- 不讀 IMSI、ICCID、金鑰。
- GET IDENTITY 回應裡的方案輸出不保留，紀錄裡只寫長度。保護方案是 null scheme 時，那一段就是明文的用戶號碼。
- App 沒有網路權限。
- 「複製報告」會把結果放進剪貼簿，內容有手機型號、Android 版本、電信業者名稱和代碼、卡片的回應。要不要貼出去由你決定。

## 需求

- Android 13 以上
- Shizuku 11 以上，root 或 adb 啟動

## 用法

1. 啟動 Shizuku。
2. 打開 SUCI Check，按「授權 Shizuku」。
3. 按「讀取 SIM 卡」。每個卡槽會各有一個結論，底下是細節。

## 測試環境

| 項目 | 版本 |
|---|---|
| 手機 | OnePlus 13（CPH2653 韌體） |
| 系統 | OxygenOS 16.0.10.600，Android 16 |
| Shizuku | 13.6.0，root 啟動（KernelSU） |

- 在 App 裡實測過「不支援」：沒有 5G 檔案的 eSIM 一張、實體 SIM 卡一張，兩張都判定「不支援 SUCI 加密」。
- 在 App 裡實測過「支援」：一張 5G SA eSIM，判定「支援 SUCI 加密（Profile A）」，由 SIM 卡計算。
- 「由手機計算」和 Profile B 的卡手邊沒有，只有單元測試。
- adb 啟動的 Shizuku 還沒實測。在有 root 的手機上改用 shell 身分（uid 2000）執行同樣的呼叫可以讀卡，但那不是真正的 adb 環境。
- 電話服務的介面每個 Android 版本可能不同。這裡對的是 Android 13 以後的簽章，只在 Android 16 上跑過。

## 命令列

不開畫面也能讀，除錯用。要 root 或 shell 身分：

```sh
CLASSPATH=$(pm path im.hiroki.sucicheck | cut -d: -f2) \
  app_process / im.hiroki.sucicheck.Cli <subId>...
```

## 建置

需要 JDK 和 Android SDK（platform 36）。用 JDK 25 建置過。

```sh
./gradlew testDebugUnitTest assembleDebug
```

APK 在 `app/build/outputs/apk/debug/`。
