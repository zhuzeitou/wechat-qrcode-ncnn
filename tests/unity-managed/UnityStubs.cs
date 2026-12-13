using System;
using System.Runtime.InteropServices;
using Unity.Collections;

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

    public class UnityException : Exception
    {
        public UnityException()
        {
        }

        public UnityException(string message)
            : base(message)
        {
        }

        public UnityException(string message, Exception innerException)
            : base(message, innerException)
        {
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
                obj.MarkDestroyed();
            }
        }

        private void MarkDestroyed()
        {
            if (_destroyed)
            {
                return;
            }

            _destroyed = true;
            OnDestroyed();
        }

        protected virtual void OnDestroyed()
        {
        }
    }

    public sealed class Texture2D : Object
    {
        private readonly byte[] _rawData;
        private readonly Color32[] _pixels;
        private GCHandle _pixelDataPin;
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

        public NativeArray<T> GetPixelData<T>(int mipLevel = 0) where T : struct
        {
            if (IsDestroyed)
            {
                throw new UnityException("Texture2D has been destroyed.");
            }

            if (!_isReadable)
            {
                throw new UnityException("Texture2D is not readable.");
            }

            if (mipLevel != 0)
            {
                throw new UnityException($"Mip level {mipLevel} is not available.");
            }

            int elementSize = Marshal.SizeOf<T>();
            if (elementSize <= 0 || _rawData.Length % elementSize != 0)
            {
                throw new UnityException($"Texture data is not compatible with {typeof(T).Name}.");
            }

            if (!_pixelDataPin.IsAllocated)
            {
                _pixelDataPin = GCHandle.Alloc(_rawData, GCHandleType.Pinned);
            }

            return new NativeArray<T>(_pixelDataPin, _rawData.Length / elementSize);
        }

        protected override void OnDestroyed()
        {
            if (_pixelDataPin.IsAllocated)
            {
                _pixelDataPin.Free();
                _pixelDataPin = default;
            }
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

    public sealed class WebCamTexture : Object
    {
        private readonly Color32[] _pixels;
        private bool _isPlaying;

        public int width { get; }
        public int height { get; }
        public string deviceName { get; }
        public bool isPlaying => _isPlaying && !IsDestroyed;
        public bool didUpdateThisFrame { get; set; }
        public bool videoVerticallyMirrored { get; set; }

        public WebCamTexture(int width, int height, int fps = 30)
        {
            this.width = width;
            this.height = height;
            deviceName = "stub-camera";
            _pixels = width > 0 && height > 0
                ? new Color32[checked(width * height)]
                : Array.Empty<Color32>();
        }

        public WebCamTexture(string deviceName, int width, int height, int fps = 30)
            : this(width, height, fps)
        {
            this.deviceName = deviceName ?? string.Empty;
        }

        public void Play()
        {
            _isPlaying = true;
            didUpdateThisFrame = true;
        }

        public void Stop()
        {
            _isPlaying = false;
        }

        public void SetPixels32(Color32[] colors)
        {
            if (IsDestroyed)
            {
                throw new UnityException("WebCamTexture has been destroyed.");
            }

            if (colors == null)
            {
                throw new ArgumentNullException(nameof(colors));
            }

            if (colors.Length < _pixels.Length)
            {
                throw new ArgumentException(
                    $"Expected at least {_pixels.Length} pixels for {width}x{height}, got {colors.Length}.",
                    nameof(colors));
            }

            Array.Copy(colors, _pixels, _pixels.Length);
            didUpdateThisFrame = true;
        }

        public Color32[] GetPixels32(Color32[] colors = null)
        {
            if (IsDestroyed)
            {
                throw new UnityException("WebCamTexture has been destroyed.");
            }

            if (colors != null)
            {
                if (colors.Length < _pixels.Length)
                {
                    throw new ArgumentException(
                        $"Expected at least {_pixels.Length} pixels for {width}x{height}, got {colors.Length}.",
                        nameof(colors));
                }

                Array.Copy(_pixels, colors, _pixels.Length);
                return colors;
            }

            Color32[] copy = new Color32[_pixels.Length];
            Array.Copy(_pixels, copy, copy.Length);
            return copy;
        }
    }
}

namespace Unity.Collections
{
    public enum Allocator
    {
        Invalid = 0,
        None = 1,
        Temp = 2,
        TempJob = 3,
        Persistent = 4
    }

    public enum NativeArrayOptions
    {
        UninitializedMemory = 0,
        ClearMemory = 1
    }

    public struct NativeArray<T> : IDisposable where T : struct
    {
        private IntPtr _buffer;
        private GCHandle _pin;
        private int _length;
        private int _elementSize;
        private bool _ownsMemory;
        private bool _created;

        public NativeArray(int length, Allocator allocator,
            NativeArrayOptions options = NativeArrayOptions.ClearMemory)
        {
            if (length < 0)
            {
                throw new ArgumentOutOfRangeException(nameof(length));
            }

            _buffer = IntPtr.Zero;
            _pin = default;
            _length = length;
            _elementSize = Marshal.SizeOf<T>();
            _ownsMemory = true;
            _created = true;

            if (length == 0)
            {
                return;
            }

            long bytes = (long)length * _elementSize;
            if (bytes > int.MaxValue)
            {
                throw new ArgumentOutOfRangeException(nameof(length), "NativeArray allocation is too large.");
            }

            _buffer = Marshal.AllocHGlobal((IntPtr)bytes);
            if (options == NativeArrayOptions.ClearMemory)
            {
                unsafe
                {
                    new Span<byte>((void*)_buffer, (int)bytes).Clear();
                }
            }
        }

        public NativeArray(T[] array, Allocator allocator)
        {
            if (array == null)
            {
                throw new ArgumentNullException(nameof(array));
            }

            _buffer = IntPtr.Zero;
            _pin = default;
            _length = array.Length;
            _elementSize = Marshal.SizeOf<T>();
            _ownsMemory = true;
            _created = true;

            if (array.Length == 0)
            {
                return;
            }

            long bytes = (long)_length * _elementSize;
            if (bytes > int.MaxValue)
            {
                throw new ArgumentOutOfRangeException(nameof(array), "NativeArray allocation is too large.");
            }

            _buffer = Marshal.AllocHGlobal((IntPtr)bytes);
            GCHandle source = GCHandle.Alloc(array, GCHandleType.Pinned);
            try
            {
                unsafe
                {
                    Buffer.MemoryCopy((void*)source.AddrOfPinnedObject(), (void*)_buffer, bytes, bytes);
                }
            }
            finally
            {
                source.Free();
            }
        }

        internal NativeArray(GCHandle pin, int length)
        {
            if (!pin.IsAllocated)
            {
                throw new ArgumentException("Pin must be allocated.", nameof(pin));
            }

            _pin = pin;
            _buffer = pin.AddrOfPinnedObject();
            _length = length;
            _elementSize = Marshal.SizeOf<T>();
            _ownsMemory = false;
            _created = true;
        }

        public int Length => _created ? _length : 0;

        public bool IsCreated => _created;

        internal IntPtr UnsafeBufferPointer => _buffer;

        public T this[int index]
        {
            get
            {
                CheckIndex(index);
                return Marshal.PtrToStructure<T>(IntPtr.Add(_buffer, index * _elementSize));
            }
            set
            {
                CheckIndex(index);
                Marshal.StructureToPtr(value, IntPtr.Add(_buffer, index * _elementSize), false);
            }
        }

        public T[] ToArray()
        {
            if (!_created || _length == 0)
            {
                return Array.Empty<T>();
            }

            T[] result = new T[_length];
            GCHandle destination = GCHandle.Alloc(result, GCHandleType.Pinned);
            try
            {
                long bytes = (long)_length * _elementSize;
                unsafe
                {
                    Buffer.MemoryCopy((void*)_buffer, (void*)destination.AddrOfPinnedObject(), bytes, bytes);
                }
            }
            finally
            {
                destination.Free();
            }

            return result;
        }

        public void Dispose()
        {
            if (!_created)
            {
                return;
            }

            if (_ownsMemory && _buffer != IntPtr.Zero)
            {
                Marshal.FreeHGlobal(_buffer);
            }

            // Non-owning views share the owner's pinned handle; the owner releases it.
            _buffer = IntPtr.Zero;
            _pin = default;
            _length = 0;
            _elementSize = 0;
            _ownsMemory = false;
            _created = false;
        }

        private void CheckIndex(int index)
        {
            if (!_created)
            {
                throw new ObjectDisposedException(nameof(NativeArray<T>));
            }

            if ((uint)index >= (uint)_length)
            {
                throw new IndexOutOfRangeException(
                    $"Index {index} is out of range for NativeArray of length {_length}.");
            }
        }
    }
}

namespace Unity.Collections.LowLevel.Unsafe
{
    public static class NativeArrayUnsafeUtility
    {
        public static unsafe void* GetUnsafeReadOnlyPtr<T>(this NativeArray<T> nativeArray) where T : struct
        {
            return (void*)nativeArray.UnsafeBufferPointer;
        }

        public static unsafe void* GetUnsafePtr<T>(this NativeArray<T> nativeArray) where T : struct
        {
            return (void*)nativeArray.UnsafeBufferPointer;
        }
    }
}
