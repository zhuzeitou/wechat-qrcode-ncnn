using System;
using System.Buffers;
using System.Runtime.InteropServices;
using System.Text;

namespace ZZT.QRCode.Native
{
    internal interface INativeBridge
    {
        int CreateDetectorWithOptions(Bridge.NativeLogger logger, uint logFlags, out Bridge.NativeDetector detector);
        int ReleaseDetector(Bridge.NativeDetector detector);
        int DetectAndDecodeData(Bridge.NativeDetector detector, ReadOnlySpan<byte> data, out Bridge.NativeResult result);
        int DetectAndDecodePath(Bridge.NativeDetector detector, string path, out Bridge.NativeResult result);
        int DetectAndDecodePixels(Bridge.NativeDetector detector, ReadOnlySpan<byte> pixels, int format,
            int width, int height, int stride, int rowOrder, out Bridge.NativeResult result);
        int DetectAndDecodePixels(Bridge.NativeDetector detector, ReadOnlySpan<byte> pixels, int format,
            int width, int height, int stride, int rowOrder, in QrcodeRegion region,
            out Bridge.NativeResult result);
        int ReleaseResult(Bridge.NativeResult result);
        int GetResultSize(Bridge.NativeResult result, ref int size);
        int GetResultText(Bridge.NativeResult result, int index, byte[] buf, ref int bufLen);
        int GetResultPoints(Bridge.NativeResult result, int index, float[] pts, ref int ptsLen);
        int CreateLogger(out Bridge.NativeLogger outLogger);
        int ReleaseLogger(Bridge.NativeLogger logger);
        int AddLoggerLogSink(Bridge.NativeLogger logger, ref Bridge.NativeLogSinkOptions options, out ulong sinkId);
        int RemoveLoggerLogSink(Bridge.NativeLogger logger, ulong sinkId);
        int SetLoggerLogSinkLevel(Bridge.NativeLogger logger, ulong sinkId, int minLevel);
    }

    internal sealed class DefaultNativeBridge : INativeBridge
    {
        internal static readonly DefaultNativeBridge Instance = new();

        public int CreateDetectorWithOptions(Bridge.NativeLogger logger, uint logFlags, out Bridge.NativeDetector detector)
        {
            if (logger.IsNull && logFlags == Bridge.DetectorLogFlagNone)
                return Bridge.CreateDetectorWithOptions(IntPtr.Zero, out detector);
            var options = new Bridge.NativeDetectorOptions
            {
                struct_size = (uint)Marshal.SizeOf<Bridge.NativeDetectorOptions>(),
                logger = logger,
                log_flags = logFlags
            };
            return Bridge.CreateDetectorWithOptions(ref options, out detector);
        }

        public int ReleaseDetector(Bridge.NativeDetector detector) => Bridge.ReleaseDetector(detector);

        public int DetectAndDecodeData(Bridge.NativeDetector detector, ReadOnlySpan<byte> data,
            out Bridge.NativeResult result)
        {
            if (data.IsEmpty)
            {
                result = default;
                return (int)QrcodeResults.ErrorCode.ErrorInvalidArgument;
            }
            return Bridge.DetectAndDecode(detector, in MemoryMarshal.GetReference(data), data.Length, out result);
        }

        public int DetectAndDecodePath(Bridge.NativeDetector detector, string path, out Bridge.NativeResult result)
            => Bridge.DetectAndDecode(detector, path, out result);

        public int DetectAndDecodePixels(Bridge.NativeDetector detector, ReadOnlySpan<byte> pixels, int format,
            int width, int height, int stride, int rowOrder, out Bridge.NativeResult result)
        {
            if (pixels.IsEmpty)
            {
                result = default;
                return (int)QrcodeResults.ErrorCode.ErrorInvalidArgument;
            }
            ref byte first = ref MemoryMarshal.GetReference(pixels);
            return rowOrder == (int)QrcodeDetector.RowOrder.TopDown
                ? Bridge.DetectAndDecode(detector, in first, format, width, height, stride, out result)
                : Bridge.DetectAndDecode(detector, in first, format, width, height, stride, rowOrder, out result);
        }

        public int DetectAndDecodePixels(Bridge.NativeDetector detector, ReadOnlySpan<byte> pixels, int format,
            int width, int height, int stride, int rowOrder, in QrcodeRegion region,
            out Bridge.NativeResult result)
        {
            if (pixels.IsEmpty)
            {
                result = default;
                return (int)QrcodeResults.ErrorCode.ErrorInvalidArgument;
            }
            ref byte first = ref MemoryMarshal.GetReference(pixels);
            var nativeRegion = new Bridge.NativeRegion
            {
                x = region.X,
                y = region.Y,
                width = region.Width,
                height = region.Height
            };
            return Bridge.DetectAndDecode(detector, in first, format, width, height, stride, rowOrder,
                in nativeRegion, out result);
        }

        public int ReleaseResult(Bridge.NativeResult result) => Bridge.ReleaseResult(result);
        public int GetResultSize(Bridge.NativeResult result, ref int size) => Bridge.GetResultSize(result, ref size);
        public int GetResultText(Bridge.NativeResult result, int index, byte[] buf, ref int bufLen)
            => Bridge.GetResultText(result, index, buf, ref bufLen);
        public int GetResultPoints(Bridge.NativeResult result, int index, float[] pts, ref int ptsLen)
            => Bridge.GetResultPoints(result, index, pts, ref ptsLen);
        public int CreateLogger(out Bridge.NativeLogger outLogger) => Bridge.CreateLogger(out outLogger);
        public int ReleaseLogger(Bridge.NativeLogger logger) => Bridge.ReleaseLogger(logger);

        public int AddLoggerLogSink(Bridge.NativeLogger logger, ref Bridge.NativeLogSinkOptions options, out ulong sinkId)
            => Bridge.AddLoggerLogSink(logger, ref options, out sinkId);

        public int RemoveLoggerLogSink(Bridge.NativeLogger logger, ulong sinkId)
            => Bridge.RemoveLoggerLogSink(logger, sinkId);

        public int SetLoggerLogSinkLevel(Bridge.NativeLogger logger, ulong sinkId, int minLevel)
            => Bridge.SetLoggerLogSinkLevel(logger, sinkId, minLevel);
    }

    internal class Bridge
    {
#if UNITY_IOS && !UNITY_EDITOR
        private const string DLLName = "__Internal";
#else
        private const string DLLName = "zzt_qrcode";
#endif

        internal struct NativeDetector
        {
            private IntPtr _nativePtr;

            public NativeDetector(IntPtr nativePtr)
            {
                _nativePtr = nativePtr;
            }

            internal IntPtr RawHandle => _nativePtr;
            internal bool IsNull => _nativePtr == IntPtr.Zero;

            public static NativeDetector Null => new() { _nativePtr = IntPtr.Zero };
        }

        internal struct NativeResult
        {
            private IntPtr _nativePtr;

            public NativeResult(IntPtr nativePtr)
            {
                _nativePtr = nativePtr;
            }

            internal IntPtr RawHandle => _nativePtr;
            internal bool IsNull => _nativePtr == IntPtr.Zero;
        }

        internal struct NativeLogger
        {
            private IntPtr _nativePtr;

            public NativeLogger(IntPtr nativePtr)
            {
                _nativePtr = nativePtr;
            }

            internal IntPtr RawHandle => _nativePtr;
            internal bool IsNull => _nativePtr == IntPtr.Zero;

            public static NativeLogger Null => new() { _nativePtr = IntPtr.Zero };
        }

        internal const uint DetectorLogFlagNone = 0u;
        internal const uint DetectorLogFlagPropagateToRuntime = 1u << 0;

        [StructLayout(LayoutKind.Sequential)]
        internal struct NativeDetectorOptions
        {
            internal uint struct_size;
            internal NativeLogger logger;
            internal uint log_flags;
        }

        [StructLayout(LayoutKind.Sequential)]
        internal struct NativeRegion
        {
            internal int x;
            internal int y;
            internal int width;
            internal int height;
        }

        [DllImport(DLLName, EntryPoint = "zzt_qrcode_create_detector_with_options",
            CallingConvention = CallingConvention.Cdecl)]
        internal static extern int CreateDetectorWithOptions(IntPtr options, out NativeDetector detector);

        [DllImport(DLLName, EntryPoint = "zzt_qrcode_create_detector_with_options",
            CallingConvention = CallingConvention.Cdecl)]
        internal static extern int CreateDetectorWithOptions(ref NativeDetectorOptions options, out NativeDetector detector);

        [DllImport(DLLName, EntryPoint = "zzt_qrcode_release_detector", CallingConvention = CallingConvention.Cdecl)]
        internal static extern int ReleaseDetector(NativeDetector detector);

        [DllImport(DLLName, EntryPoint = "zzt_qrcode_detect_and_decode_data",
            CallingConvention = CallingConvention.Cdecl)]
        internal static extern int DetectAndDecode(NativeDetector detector, in byte data, int dataLen,
            out NativeResult resultPtr);

        [DllImport(DLLName, EntryPoint = "zzt_qrcode_detect_and_decode_path_u16",
            CallingConvention = CallingConvention.Cdecl)]
        internal static extern int DetectAndDecode(NativeDetector detector,
            [MarshalAs(UnmanagedType.LPWStr)] string path, out NativeResult result);

        [DllImport(DLLName, EntryPoint = "zzt_qrcode_detect_and_decode_pixels",
            CallingConvention = CallingConvention.Cdecl)]
        internal static extern int DetectAndDecode(NativeDetector detector, in byte pixels, int format, int width,
            int height, int stride, out NativeResult result);

        [DllImport(DLLName, EntryPoint = "zzt_qrcode_detect_and_decode_pixels_ex", CallingConvention = CallingConvention.Cdecl)]
        internal static extern int DetectAndDecode(NativeDetector detector, in byte pixels, int format, int width,
            int height, int stride, int rowOrder, out NativeResult result);

        [DllImport(DLLName, EntryPoint = "zzt_qrcode_detect_and_decode_pixels_roi",
            CallingConvention = CallingConvention.Cdecl)]
        internal static extern int DetectAndDecode(NativeDetector detector, in byte pixels, int format, int width,
            int height, int stride, int rowOrder, in NativeRegion region, out NativeResult result);

        [DllImport(DLLName, EntryPoint = "zzt_qrcode_release_result", CallingConvention = CallingConvention.Cdecl)]
        internal static extern int ReleaseResult(NativeResult result);

        [DllImport(DLLName, EntryPoint = "zzt_qrcode_get_result_size", CallingConvention = CallingConvention.Cdecl)]
        internal static extern int GetResultSize(NativeResult result, ref int size);

        [DllImport(DLLName, EntryPoint = "zzt_qrcode_get_result_text", CallingConvention = CallingConvention.Cdecl)]
        internal static extern int GetResultText(NativeResult result, int index, [Out] byte[] buf, ref int bufLen);

        [DllImport(DLLName, EntryPoint = "zzt_qrcode_get_result_points", CallingConvention = CallingConvention.Cdecl)]
        internal static extern int GetResultPoints(NativeResult result, int index, [Out] float[] pts, ref int ptsLen);

        [StructLayout(LayoutKind.Sequential)]
        internal struct NativeLogEvent
        {
            internal uint struct_size;
            internal int level;
            internal int error_code;
            internal ulong detector_id;
            internal ulong result_id;
            internal IntPtr operation;
            internal uint operation_len;
            internal IntPtr message;
            internal uint message_len;
        }

        [UnmanagedFunctionPointer(CallingConvention.Cdecl)]
        internal delegate void NativeLogCallback(IntPtr eventPtr, IntPtr userData);

        [UnmanagedFunctionPointer(CallingConvention.Cdecl)]
        internal delegate void NativeLogUserDataDestroy(IntPtr userData);

        [StructLayout(LayoutKind.Sequential)]
        internal struct NativeLogSinkOptions
        {
            internal uint struct_size;
            [MarshalAs(UnmanagedType.FunctionPtr)]
            internal NativeLogCallback callback;
            internal IntPtr user_data;
            [MarshalAs(UnmanagedType.FunctionPtr)]
            internal NativeLogUserDataDestroy destroy_user_data;
            internal int min_level;
        }

        // Native keeps both delegates after registration. These fields therefore remain
        // rooted for the complete managed process lifetime.
        private static readonly NativeLogCallback NativeLogCallbackRoot = OnNativeLogCallback;
        private static readonly NativeLogUserDataDestroy NativeLogDestroyRoot = OnNativeLogDestroy;


        [DllImport(DLLName, EntryPoint = "zzt_qrcode_add_runtime_log_sink",
            CallingConvention = CallingConvention.Cdecl)]
        internal static extern int AddRuntimeLogSink(ref NativeLogSinkOptions options, out ulong sinkId);

        [DllImport(DLLName, EntryPoint = "zzt_qrcode_remove_runtime_log_sink",
            CallingConvention = CallingConvention.Cdecl)]
        internal static extern int RemoveRuntimeLogSink(ulong sinkId);

        [DllImport(DLLName, EntryPoint = "zzt_qrcode_set_runtime_log_sink_level",
            CallingConvention = CallingConvention.Cdecl)]
        internal static extern int SetRuntimeLogSinkLevel(ulong sinkId, int minLevel);

        [DllImport(DLLName, EntryPoint = "zzt_qrcode_create_logger", CallingConvention = CallingConvention.Cdecl)]
        internal static extern int CreateLogger(out NativeLogger outLogger);

        [DllImport(DLLName, EntryPoint = "zzt_qrcode_release_logger", CallingConvention = CallingConvention.Cdecl)]
        internal static extern int ReleaseLogger(NativeLogger logger);

        [DllImport(DLLName, EntryPoint = "zzt_qrcode_logger_add_sink", CallingConvention = CallingConvention.Cdecl)]
        internal static extern int AddLoggerLogSink(NativeLogger logger, ref NativeLogSinkOptions options, out ulong sinkId);

        [DllImport(DLLName, EntryPoint = "zzt_qrcode_logger_remove_sink", CallingConvention = CallingConvention.Cdecl)]
        internal static extern int RemoveLoggerLogSink(NativeLogger logger, ulong sinkId);

        [DllImport(DLLName, EntryPoint = "zzt_qrcode_logger_set_sink_level", CallingConvention = CallingConvention.Cdecl)]
        internal static extern int SetLoggerLogSinkLevel(NativeLogger logger, ulong sinkId, int minLevel);

        internal static NativeLogSinkOptions CreateLogSinkOptions(IntPtr userData, int minLevel)
        {
            return new NativeLogSinkOptions
            {
                struct_size = (uint)Marshal.SizeOf<NativeLogSinkOptions>(),
                callback = NativeLogCallbackRoot,
                user_data = userData,
                destroy_user_data = NativeLogDestroyRoot,
                min_level = minLevel
            };
        }

#if (UNITY_IOS || ENABLE_IL2CPP) && !UNITY_EDITOR
        [AOT.MonoPInvokeCallback(typeof(NativeLogCallback))]
#endif
        private static void OnNativeLogCallback(IntPtr eventPtr, IntPtr userData)
        {
            bool entered = false;
            try
            {
                var lifetime = (ManagedLogSink.NativeSinkLifetime)GCHandle.FromIntPtr(userData).Target;
                ManagedLogSink.EnterNativeLogCallback();
                entered = true;
                if (TryMarshalLogEvent(eventPtr, out var logEvent))
                    lifetime.Owner.DispatchFromNative(logEvent);
            }
            catch
            {
                // No managed exception may cross a reverse P/Invoke boundary.
            }
            finally
            {
                if (entered)
                {
                    try
                    {
                        ManagedLogSink.ExitNativeLogCallback();
                    }
                    catch
                    {
                        // Callback bookkeeping must not leak across the ABI boundary.
                    }
                }
            }
        }

#if (UNITY_IOS || ENABLE_IL2CPP) && !UNITY_EDITOR
        [AOT.MonoPInvokeCallback(typeof(NativeLogUserDataDestroy))]
#endif
        private static void OnNativeLogDestroy(IntPtr userData)
        {
            try
            {
                var lifetime = (ManagedLogSink.NativeSinkLifetime)GCHandle.FromIntPtr(userData).Target;
                lifetime.Owner.OnNativeLogSinkDestroyed(lifetime);
            }
            catch
            {
                // Native teardown must complete even if managed cleanup fails.
            }
            finally
            {
                try
                {
                    ManagedLogSink.FinalizeNativeLogSinkLifetime(userData);
                }
                catch
                {
                    // A malformed stale pointer must not cross into native code.
                }
            }
        }

        internal static bool TryMarshalLogEvent(IntPtr eventPtr, out QrcodeLogEvent logEvent)
        {
            logEvent = default;
            if (eventPtr == IntPtr.Zero || (uint)Marshal.ReadInt32(eventPtr) < Marshal.SizeOf<NativeLogEvent>())
                return false;

            var data = Marshal.PtrToStructure<NativeLogEvent>(eventPtr);
            if ((uint)data.level > (uint)QrcodeLog.LogLevel.Error) return false;
            logEvent = new QrcodeLogEvent((QrcodeLog.LogLevel)data.level,
                QrcodeResults.MapErrorCode(data.error_code), PtrToUTF8(data.operation, data.operation_len),
                PtrToUTF8(data.message, data.message_len), data.detector_id, data.result_id);
            return true;
        }

        private static string PtrToUTF8(IntPtr ptr, uint length)
        {
            if (ptr == IntPtr.Zero || length == 0 || length > int.MaxValue) return string.Empty;
            var buffer = ArrayPool<byte>.Shared.Rent((int)length);
            try
            {
                Marshal.Copy(ptr, buffer, 0, (int)length);
                return Encoding.UTF8.GetString(buffer, 0, (int)length);
            }
            finally
            {
                ArrayPool<byte>.Shared.Return(buffer);
            }
        }
    }
}
