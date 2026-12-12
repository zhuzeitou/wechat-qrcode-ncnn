using System;

namespace ZZT.QRCode
{
    /// <summary>The native QR code detector could not be created.</summary>
    public sealed class QrcodeInitializationException : InvalidOperationException
    {
        public QrcodeResults.ErrorCode ErrorCode { get; }

        public QrcodeInitializationException(QrcodeResults.ErrorCode errorCode)
            : this(errorCode, $"Failed to initialize QRCode detector: {errorCode}") { }

        public QrcodeInitializationException(QrcodeResults.ErrorCode errorCode, string message) : base(message)
        {
            ErrorCode = errorCode;
        }
    }
}
