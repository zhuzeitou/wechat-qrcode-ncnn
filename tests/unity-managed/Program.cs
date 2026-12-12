using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.IO;
using System.Linq;
using System.Reflection;
using System.Runtime.InteropServices;
using NUnit.Framework;

namespace ZZT.QRCode.ManagedTests
{
    internal static class Program
    {
        private const string NativeLibraryName = "zzt_qrcode";

        public static int Main(string[] args)
        {
            if (!TryParseArgs(args, out string nativeDir, out int? expectedPointerSize, out bool showHelp, out string parseError))
            {
                Console.Error.WriteLine($"Argument error: {parseError}");
                PrintUsage(Console.Error);
                return 2;
            }

            if (showHelp)
            {
                PrintUsage(Console.Out);
                return 0;
            }

            if (expectedPointerSize.HasValue && IntPtr.Size != expectedPointerSize.Value)
            {
                Console.Error.WriteLine(
                    $"Pointer size mismatch: expected {expectedPointerSize.Value} bytes, actual {IntPtr.Size} bytes.");
                return 1;
            }

            if (string.IsNullOrWhiteSpace(nativeDir))
            {
                nativeDir = Environment.GetEnvironmentVariable("ZZT_QRCODE_NATIVE_DIR");
            }

            if (string.IsNullOrWhiteSpace(nativeDir))
            {
                Console.Error.WriteLine(
                    "Native library directory is required. Pass --native-dir <dir> or set ZZT_QRCODE_NATIVE_DIR.");
                return 2;
            }

            string resolvedNativeDir = Path.GetFullPath(nativeDir);
            if (!Directory.Exists(resolvedNativeDir))
            {
                Console.Error.WriteLine($"Native library directory does not exist: '{resolvedNativeDir}'.");
                return 1;
            }

            string nativeLibPath = Path.Combine(resolvedNativeDir, GetNativeLibraryFileName());
            NativeLibrary.SetDllImportResolver(typeof(QrcodeDetector).Assembly, (libraryName, assembly, searchPath) =>
            {
                if (!string.Equals(libraryName, NativeLibraryName, StringComparison.Ordinal))
                {
                    return IntPtr.Zero;
                }

                if (!File.Exists(nativeLibPath))
                {
                    throw new DllNotFoundException($"Native library '{NativeLibraryName}' not found at '{nativeLibPath}'.");
                }

                return NativeLibrary.Load(nativeLibPath);
            });

            Console.WriteLine($"Pointer size: {IntPtr.Size} bytes");
            Console.WriteLine($"Native directory: {resolvedNativeDir}");

            return RunAllTests(typeof(Program).Assembly);
        }

        private static int RunAllTests(Assembly assembly)
        {
            Type[] fixtureTypes = assembly.GetTypes()
                .Where(t => t.IsClass && !t.IsAbstract && !t.IsGenericTypeDefinition &&
                            t.GetCustomAttributes(typeof(TestFixtureAttribute), inherit: true).Length > 0)
                .OrderBy(t => t.FullName, StringComparer.Ordinal)
                .ToArray();

            int total = 0;
            int passed = 0;
            int failed = 0;
            var totalStopwatch = Stopwatch.StartNew();

            foreach (Type fixtureType in fixtureTypes)
            {
                MethodInfo[] setUpMethods = GetLifecycleMethods(fixtureType, typeof(SetUpAttribute), baseFirst: true);
                MethodInfo[] tearDownMethods = GetLifecycleMethods(fixtureType, typeof(TearDownAttribute), baseFirst: false);
                MethodInfo[] testMethods = fixtureType
                    .GetMethods(BindingFlags.Public | BindingFlags.NonPublic | BindingFlags.Instance)
                    .Where(m => m.GetCustomAttributes(typeof(TestAttribute), inherit: false).Length > 0)
                    .OrderBy(m => m.Name, StringComparer.Ordinal)
                    .ToArray();

                if (testMethods.Length == 0)
                {
                    continue;
                }

                object fixtureInstance;
                try
                {
                    fixtureInstance = Activator.CreateInstance(fixtureType, nonPublic: true);
                }
                catch (Exception ex)
                {
                    Exception root = Unwrap(ex);
                    foreach (MethodInfo testMethod in testMethods)
                    {
                        total++;
                        failed++;
                        Console.Error.WriteLine(
                            $"[FAIL] {fixtureType.Name}.{testMethod.Name} (fixture creation failed: {root.GetType().Name}: {root.Message})");
                    }
                    continue;
                }

                foreach (MethodInfo testMethod in testMethods)
                {
                    total++;
                    var testStopwatch = Stopwatch.StartNew();
                    Exception failure = null;

                    if (testMethod.ReturnType != typeof(void) || testMethod.GetParameters().Length != 0)
                    {
                        failure = new InvalidOperationException(
                            $"Test method '{fixtureType.Name}.{testMethod.Name}' must be parameterless and return void.");
                    }
                    else
                    {
                        try
                        {
                            InvokeLifecycle(fixtureInstance, setUpMethods);
                            testMethod.Invoke(fixtureInstance, null);
                        }
                        catch (Exception ex)
                        {
                            failure = Unwrap(ex);
                        }
                        finally
                        {
                            try
                            {
                                InvokeLifecycle(fixtureInstance, tearDownMethods);
                            }
                            catch (Exception tearDownEx)
                            {
                                Exception rootTearDown = Unwrap(tearDownEx);
                                if (failure == null)
                                {
                                    failure = rootTearDown;
                                }
                                else
                                {
                                    Console.Error.WriteLine(
                                        $"  [TearDown Error] {fixtureType.Name}.{testMethod.Name}: {rootTearDown}");
                                }
                            }
                        }
                    }

                    testStopwatch.Stop();
                    if (failure == null)
                    {
                        passed++;
                        Console.WriteLine(
                            $"[PASS] {fixtureType.Name}.{testMethod.Name} ({testStopwatch.ElapsedMilliseconds} ms)");
                    }
                    else
                    {
                        failed++;
                        Console.Error.WriteLine(
                            $"[FAIL] {fixtureType.Name}.{testMethod.Name} ({testStopwatch.ElapsedMilliseconds} ms)");
                        Console.Error.WriteLine(failure.ToString());
                    }
                }
            }

            totalStopwatch.Stop();
            Console.WriteLine(
                $"Test run finished: Total={total}, Passed={passed}, Failed={failed}, Duration={totalStopwatch.ElapsedMilliseconds} ms");

            if (total == 0)
            {
                Console.Error.WriteLine("No [Test] methods were discovered.");
                return 1;
            }

            return failed == 0 ? 0 : 1;
        }

        private static MethodInfo[] GetLifecycleMethods(Type fixtureType, Type attributeType, bool baseFirst)
        {
            var hierarchy = new List<Type>();
            for (Type current = fixtureType; current != null && current != typeof(object); current = current.BaseType)
            {
                hierarchy.Add(current);
            }

            if (baseFirst)
            {
                hierarchy.Reverse();
            }

            var methods = new List<MethodInfo>();
            foreach (Type type in hierarchy)
            {
                IEnumerable<MethodInfo> declared = type
                    .GetMethods(BindingFlags.Public | BindingFlags.NonPublic | BindingFlags.Instance | BindingFlags.DeclaredOnly)
                    .Where(m => m.GetCustomAttributes(attributeType, inherit: false).Length > 0)
                    .OrderBy(m => m.Name, StringComparer.Ordinal);
                methods.AddRange(declared);
            }

            return methods.ToArray();
        }

        private static void InvokeLifecycle(object instance, MethodInfo[] methods)
        {
            foreach (MethodInfo method in methods)
            {
                if (method.GetParameters().Length != 0)
                {
                    throw new InvalidOperationException(
                        $"Lifecycle method '{method.DeclaringType?.Name}.{method.Name}' must be parameterless.");
                }

                method.Invoke(instance, null);
            }
        }

        private static Exception Unwrap(Exception ex)
        {
            while (ex is TargetInvocationException tie && tie.InnerException != null)
            {
                ex = tie.InnerException;
            }

            return ex;
        }

        private static string GetNativeLibraryFileName()
        {
            if (OperatingSystem.IsWindows())
            {
                return "zzt_qrcode.dll";
            }

            if (OperatingSystem.IsMacOS())
            {
                return "libzzt_qrcode.dylib";
            }

            return "libzzt_qrcode.so";
        }

        private static bool TryParseArgs(
            string[] args,
            out string nativeDir,
            out int? expectedPointerSize,
            out bool showHelp,
            out string error)
        {
            nativeDir = null;
            expectedPointerSize = null;
            showHelp = false;
            error = null;

            for (int i = 0; i < args.Length; i++)
            {
                string arg = args[i];
                if (arg == "-h" || arg == "--help")
                {
                    showHelp = true;
                    return true;
                }

                if (arg == "--native-dir")
                {
                    if (i + 1 >= args.Length)
                    {
                        error = "Missing value for --native-dir.";
                        return false;
                    }

                    nativeDir = args[++i];
                }
                else if (arg.StartsWith("--native-dir=", StringComparison.Ordinal))
                {
                    nativeDir = arg.Substring("--native-dir=".Length);
                }
                else if (arg == "--expect-pointer-size")
                {
                    if (i + 1 >= args.Length)
                    {
                        error = "Missing value for --expect-pointer-size.";
                        return false;
                    }

                    if (!TryParsePointerSize(args[++i], out int size))
                    {
                        error = "--expect-pointer-size must be 4 or 8.";
                        return false;
                    }

                    expectedPointerSize = size;
                }
                else if (arg.StartsWith("--expect-pointer-size=", StringComparison.Ordinal))
                {
                    string raw = arg.Substring("--expect-pointer-size=".Length);
                    if (!TryParsePointerSize(raw, out int size))
                    {
                        error = "--expect-pointer-size must be 4 or 8.";
                        return false;
                    }

                    expectedPointerSize = size;
                }
                else
                {
                    error = $"Unknown argument: '{arg}'.";
                    return false;
                }
            }

            return true;
        }

        private static bool TryParsePointerSize(string raw, out int size)
        {
            return int.TryParse(raw, out size) && (size == 4 || size == 8);
        }

        private static void PrintUsage(TextWriter writer)
        {
            writer.WriteLine(
                "Usage: ZZT.QRCode.ManagedTests [--native-dir <dir>] [--expect-pointer-size <4|8>]");
        }
    }
}
