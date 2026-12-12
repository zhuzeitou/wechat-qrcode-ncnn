using System;
using System.Runtime.InteropServices;

namespace UnityEngine
{
    public enum RuntimeInitializeLoadType
    {
        AfterSceneLoad = 0,
        BeforeSceneLoad = 1,
        AfterAssembliesLoaded = 2,
        BeforeSplashScreen = 3,
        SubsystemRegistration = 4
    }

    [AttributeUsage(AttributeTargets.Method, AllowMultiple = false)]
    public sealed class RuntimeInitializeOnLoadMethodAttribute : Attribute
    {
        public RuntimeInitializeLoadType loadType { get; }

        public RuntimeInitializeOnLoadMethodAttribute()
        {
            loadType = RuntimeInitializeLoadType.AfterSceneLoad;
        }

        public RuntimeInitializeOnLoadMethodAttribute(RuntimeInitializeLoadType loadType)
        {
            this.loadType = loadType;
        }
    }

    public static class Application
    {
        public static event Action quitting;

        internal static void InvokeQuitting()
        {
            quitting?.Invoke();
        }
    }

    public enum TextureFormat
    {
        Alpha8 = 1,
        RGB24 = 3,
        RGBA32 = 4,
        ARGB32 = 5,
        RGB565 = 7,
        BGRA32 = 14,
        R8 = 63
    }

    [StructLayout(LayoutKind.Sequential)]
    public struct Color32
    {
        public byte r;
        public byte g;
        public byte b;
        public byte a;

        public Color32(byte r, byte g, byte b, byte a)
        {
            this.r = r;
            this.g = g;
            this.b = b;
            this.a = a;
        }
    }

    public class Object
    {
        private bool _destroyed;

        protected bool IsDestroyed => _destroyed;

        public static implicit operator bool(Object exists)
        {
            return exists != null && !exists._destroyed;
        }

        public static void DestroyImmediate(Object obj)
        {
            if (obj != null)
            {
                obj._destroyed = true;
            }
        }
    }

    public sealed class Texture2D : Object
    {
        private readonly byte[] _rawData;
        private readonly Color32[] _pixels;
        private bool _isReadable;

        public int width { get; }
        public int height { get; }
        public TextureFormat format { get; }
        public bool isReadable => !IsDestroyed && _isReadable;

        public Texture2D(int width, int height)
            : this(width, height, TextureFormat.RGBA32, false)
        {
        }

        public Texture2D(int width, int height, TextureFormat textureFormat, bool mipChain)
        {
            if (width <= 0)
            {
                throw new ArgumentOutOfRangeException(nameof(width), "Texture width must be positive.");
            }

            if (height <= 0)
            {
                throw new ArgumentOutOfRangeException(nameof(height), "Texture height must be positive.");
            }

            int bpp = GetBytesPerPixel(textureFormat);
            int pixelCount = checked(width * height);
            int rawLength = checked(pixelCount * bpp);

            this.width = width;
            this.height = height;
            format = textureFormat;
            _isReadable = true;
            _pixels = new Color32[pixelCount];
            _rawData = new byte[rawLength];
        }

        public void LoadRawTextureData(byte[] data)
        {
            EnsureReadable();
            if (data == null)
            {
                throw new ArgumentNullException(nameof(data));
            }

            if (data.Length < _rawData.Length)
            {
                throw new ArgumentException(
                    $"Expected at least {_rawData.Length} bytes for {width}x{height} {format}, got {data.Length}.",
                    nameof(data));
            }

            Buffer.BlockCopy(data, 0, _rawData, 0, _rawData.Length);
            DecodeRawToPixels();
        }

        public byte[] GetRawTextureData()
        {
            EnsureReadable();
            byte[] copy = new byte[_rawData.Length];
            Buffer.BlockCopy(_rawData, 0, copy, 0, copy.Length);
            return copy;
        }

        public void SetPixels32(Color32[] colors)
        {
            EnsureReadable();
            if (colors == null)
            {
                throw new ArgumentNullException(nameof(colors));
            }

            if (colors.Length != _pixels.Length)
            {
                throw new ArgumentException(
                    $"Expected {_pixels.Length} pixels for {width}x{height}, got {colors.Length}.",
                    nameof(colors));
            }

            Array.Copy(colors, _pixels, _pixels.Length);
            EncodePixelsToRaw();
        }

        public Color32[] GetPixels32()
        {
            EnsureReadable();
            Color32[] copy = new Color32[_pixels.Length];
            Array.Copy(_pixels, copy, copy.Length);
            return copy;
        }

        public void Apply(bool updateMipmaps = true, bool makeNoLongerReadable = false)
        {
            EnsureReadable();
            if (makeNoLongerReadable)
            {
                _isReadable = false;
            }
        }

        private void EnsureReadable()
        {
            if (IsDestroyed)
            {
                throw new InvalidOperationException("Texture2D has been destroyed.");
            }

            if (!_isReadable)
            {
                throw new InvalidOperationException("Texture2D is not readable.");
            }
        }

        private static int GetBytesPerPixel(TextureFormat textureFormat)
        {
            switch (textureFormat)
            {
                case TextureFormat.Alpha8:
                case TextureFormat.R8:
                    return 1;
                case TextureFormat.RGB565:
                    return 2;
                case TextureFormat.RGB24:
                    return 3;
                case TextureFormat.RGBA32:
                case TextureFormat.BGRA32:
                case TextureFormat.ARGB32:
                    return 4;
                default:
                    throw new ArgumentException($"Unsupported TextureFormat: {textureFormat}.", nameof(textureFormat));
            }
        }

        private void DecodeRawToPixels()
        {
            int count = _pixels.Length;
            switch (format)
            {
                case TextureFormat.Alpha8:
                    for (int i = 0; i < count; i++)
                    {
                        _pixels[i] = new Color32(255, 255, 255, _rawData[i]);
                    }
                    break;
                case TextureFormat.R8:
                    for (int i = 0; i < count; i++)
                    {
                        _pixels[i] = new Color32(_rawData[i], 0, 0, 255);
                    }
                    break;
                case TextureFormat.RGB565:
                    for (int i = 0; i < count; i++)
                    {
                        int o = i * 2;
                        ushort packed = (ushort)(_rawData[o] | (_rawData[o + 1] << 8));
                        byte r5 = (byte)((packed >> 11) & 0x1F);
                        byte g6 = (byte)((packed >> 5) & 0x3F);
                        byte b5 = (byte)(packed & 0x1F);
                        byte r = (byte)((r5 << 3) | (r5 >> 2));
                        byte g = (byte)((g6 << 2) | (g6 >> 4));
                        byte b = (byte)((b5 << 3) | (b5 >> 2));
                        _pixels[i] = new Color32(r, g, b, 255);
                    }
                    break;
                case TextureFormat.RGB24:
                    for (int i = 0; i < count; i++)
                    {
                        int o = i * 3;
                        _pixels[i] = new Color32(_rawData[o], _rawData[o + 1], _rawData[o + 2], 255);
                    }
                    break;
                case TextureFormat.RGBA32:
                    for (int i = 0; i < count; i++)
                    {
                        int o = i * 4;
                        _pixels[i] = new Color32(_rawData[o], _rawData[o + 1], _rawData[o + 2], _rawData[o + 3]);
                    }
                    break;
                case TextureFormat.BGRA32:
                    for (int i = 0; i < count; i++)
                    {
                        int o = i * 4;
                        _pixels[i] = new Color32(_rawData[o + 2], _rawData[o + 1], _rawData[o], _rawData[o + 3]);
                    }
                    break;
                case TextureFormat.ARGB32:
                    for (int i = 0; i < count; i++)
                    {
                        int o = i * 4;
                        _pixels[i] = new Color32(_rawData[o + 1], _rawData[o + 2], _rawData[o + 3], _rawData[o]);
                    }
                    break;
            }
        }

        private void EncodePixelsToRaw()
        {
            int count = _pixels.Length;
            switch (format)
            {
                case TextureFormat.Alpha8:
                    for (int i = 0; i < count; i++)
                    {
                        _rawData[i] = _pixels[i].a;
                    }
                    break;
                case TextureFormat.R8:
                    for (int i = 0; i < count; i++)
                    {
                        _rawData[i] = _pixels[i].r;
                    }
                    break;
                case TextureFormat.RGB565:
                    for (int i = 0; i < count; i++)
                    {
                        Color32 c = _pixels[i];
                        ushort packed = (ushort)(((c.r >> 3) << 11) | ((c.g >> 2) << 5) | (c.b >> 3));
                        int o = i * 2;
                        _rawData[o] = (byte)(packed & 0xFF);
                        _rawData[o + 1] = (byte)(packed >> 8);
                    }
                    break;
                case TextureFormat.RGB24:
                    for (int i = 0; i < count; i++)
                    {
                        Color32 c = _pixels[i];
                        int o = i * 3;
                        _rawData[o] = c.r;
                        _rawData[o + 1] = c.g;
                        _rawData[o + 2] = c.b;
                    }
                    break;
                case TextureFormat.RGBA32:
                    for (int i = 0; i < count; i++)
                    {
                        Color32 c = _pixels[i];
                        int o = i * 4;
                        _rawData[o] = c.r;
                        _rawData[o + 1] = c.g;
                        _rawData[o + 2] = c.b;
                        _rawData[o + 3] = c.a;
                    }
                    break;
                case TextureFormat.BGRA32:
                    for (int i = 0; i < count; i++)
                    {
                        Color32 c = _pixels[i];
                        int o = i * 4;
                        _rawData[o] = c.b;
                        _rawData[o + 1] = c.g;
                        _rawData[o + 2] = c.r;
                        _rawData[o + 3] = c.a;
                    }
                    break;
                case TextureFormat.ARGB32:
                    for (int i = 0; i < count; i++)
                    {
                        Color32 c = _pixels[i];
                        int o = i * 4;
                        _rawData[o] = c.a;
                        _rawData[o + 1] = c.r;
                        _rawData[o + 2] = c.g;
                        _rawData[o + 3] = c.b;
                    }
                    break;
            }
        }
    }
}
