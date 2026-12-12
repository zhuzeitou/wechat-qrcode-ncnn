namespace ZZT.QRCode
{
    /// <summary>Copied log data. IDs are diagnostic only; zero means no associated object.</summary>
    public readonly struct QrcodeLogEvent
    {
        public QrcodeLog.LogLevel Level { get; }
        public QrcodeResults.ErrorCode ErrorCode { get; }
        public string Operation { get; }
        public string Message { get; }
        public ulong DetectorId { get; }
        public ulong ResultId { get; }

        public QrcodeLogEvent(QrcodeLog.LogLevel level, QrcodeResults.ErrorCode errorCode,
            string operation, string message, ulong detectorId, ulong resultId)
        {
            Level = level;
            ErrorCode = errorCode;
            Operation = operation ?? string.Empty;
            Message = message ?? string.Empty;
            DetectorId = detectorId;
            ResultId = resultId;
        }
    }
}
