using System;

namespace ZZT.QRCode
{
    /// <summary>
    /// Rectangular region of interest in full-image top-left pixel coordinates.
    /// <para>
    /// The rectangle covers columns [X, X + Width) and rows [Y, Y + Height).
    /// Empty or out-of-bounds rectangles are rejected instead of clipped.
    /// </para>
    /// </summary>
    public readonly struct QrcodeRegion : IEquatable<QrcodeRegion>
    {
        /// <summary>Left edge in pixels.</summary>
        public int X { get; }
        /// <summary>Top edge in pixels.</summary>
        public int Y { get; }
        /// <summary>Region width in pixels.</summary>
        public int Width { get; }
        /// <summary>Region height in pixels.</summary>
        public int Height { get; }

        public QrcodeRegion(int x, int y, int width, int height)
        {
            X = x;
            Y = y;
            Width = width;
            Height = height;
        }

        internal bool Fits(int imageWidth, int imageHeight) =>
            X >= 0 && Y >= 0 && Width > 0 && Height > 0 &&
            X <= imageWidth && Y <= imageHeight &&
            Width <= imageWidth - X && Height <= imageHeight - Y;

        public bool Equals(QrcodeRegion other) =>
            X == other.X && Y == other.Y && Width == other.Width && Height == other.Height;

        public override bool Equals(object obj) => obj is QrcodeRegion other && Equals(other);

        public override int GetHashCode()
        {
            unchecked
            {
                int hash = X;
                hash = (hash * 397) ^ Y;
                hash = (hash * 397) ^ Width;
                hash = (hash * 397) ^ Height;
                return hash;
            }
        }

        public static bool operator ==(QrcodeRegion left, QrcodeRegion right) => left.Equals(right);

        public static bool operator !=(QrcodeRegion left, QrcodeRegion right) => !left.Equals(right);

        public override string ToString() => $"QrcodeRegion({X}, {Y}, {Width}, {Height})";
    }
}
