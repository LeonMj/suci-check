package im.hiroki.sucicheck;

// 由 Shizuku 以 root 或 shell 身分執行的讀卡服務。
interface ICardReader {
    // Shizuku 規定的結束方法，編號固定。
    void destroy() = 16777114;

    // 對指定門號的卡片開邏輯通道並選取 AID。回傳 "OK:<選取回應>" 或 "ERR:<原因>"。
    String open(int subId, String aid) = 1;

    // 在已開的通道送一個 APDU（十六進位）。只放行讀取類指令。回傳回應或 "ERR:<原因>"。
    String transmit(String apduHex) = 2;

    void close() = 3;

    int uid() = 4;
}
