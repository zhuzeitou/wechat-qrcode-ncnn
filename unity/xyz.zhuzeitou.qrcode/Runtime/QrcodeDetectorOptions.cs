namespace ZZT.QRCode
{
    /// <summary>Immutable log route. Detectors borrow the logger, never its ownership.</summary>
    public sealed class QrcodeDetectorOptions
    {
        public QrcodeLogger Logger { get; }
        public bool PropagateToRuntime { get; }

        public QrcodeDetectorOptions(QrcodeLogger logger = null, bool propagateToRuntime = false)
        {
            Logger = logger;
            PropagateToRuntime = propagateToRuntime;
        }
    }
}
