using System;

namespace NUnit.Framework
{
    [AttributeUsage(AttributeTargets.Class, AllowMultiple = false, Inherited = true)]
    public sealed class TestFixtureAttribute : Attribute
    {
    }

    [AttributeUsage(AttributeTargets.Method, AllowMultiple = false, Inherited = false)]
    public sealed class TestAttribute : Attribute
    {
    }

    [AttributeUsage(AttributeTargets.Method, AllowMultiple = false, Inherited = false)]
    public sealed class SetUpAttribute : Attribute
    {
    }

    [AttributeUsage(AttributeTargets.Method, AllowMultiple = false, Inherited = false)]
    public sealed class TearDownAttribute : Attribute
    {
    }

    public class AssertionException : Exception
    {
        public AssertionException(string message)
            : base(message)
        {
        }

        public AssertionException(string message, Exception innerException)
            : base(message, innerException)
        {
        }
    }

    public static class Assert
    {
        public static void AreEqual(object expected, object actual, string message = null)
        {
            if (!Equals(expected, actual))
            {
                throw new AssertionException(FormatMessage(
                    $"Expected: {FormatValue(expected)}{Environment.NewLine}  But was:  {FormatValue(actual)}",
                    message));
            }
        }

        public static void AreNotEqual(object expected, object actual, string message = null)
        {
            if (Equals(expected, actual))
            {
                throw new AssertionException(FormatMessage(
                    $"Expected: not equal to {FormatValue(expected)}{Environment.NewLine}  But was:  {FormatValue(actual)}",
                    message));
            }
        }

        public static void IsTrue(bool condition, string message = null)
        {
            if (!condition)
            {
                throw new AssertionException(FormatMessage(
                    $"Expected: True{Environment.NewLine}  But was:  False",
                    message));
            }
        }

        public static void IsFalse(bool condition, string message = null)
        {
            if (condition)
            {
                throw new AssertionException(FormatMessage(
                    $"Expected: False{Environment.NewLine}  But was:  True",
                    message));
            }
        }

        public static void IsNull(object anObject, string message = null)
        {
            if (anObject != null)
            {
                throw new AssertionException(FormatMessage(
                    $"Expected: null{Environment.NewLine}  But was:  {FormatValue(anObject)}",
                    message));
            }
        }

        public static void IsNotNull(object anObject, string message = null)
        {
            if (anObject == null)
            {
                throw new AssertionException(FormatMessage(
                    $"Expected: not null{Environment.NewLine}  But was:  null",
                    message));
            }
        }

        public static void Fail(string message = null)
        {
            throw new AssertionException(string.IsNullOrEmpty(message) ? "Assertion failed." : message);
        }

        public static TException Throws<TException>(Action code, string message = null)
            where TException : Exception
        {
            if (code == null)
            {
                throw new ArgumentNullException(nameof(code));
            }

            try
            {
                code();
            }
            catch (Exception ex)
            {
                if (ex.GetType() == typeof(TException))
                {
                    return (TException)ex;
                }

                throw new AssertionException(FormatMessage(
                    $"Expected: <{typeof(TException).FullName}>{Environment.NewLine}  But was:  <{ex.GetType().FullName}> ({ex.Message})",
                    message), ex);
            }

            throw new AssertionException(FormatMessage(
                $"Expected: <{typeof(TException).FullName}>{Environment.NewLine}  But was:  no exception was thrown",
                message));
        }

        private static string FormatMessage(string detail, string userMessage)
        {
            return string.IsNullOrEmpty(userMessage)
                ? detail
                : $"{userMessage}{Environment.NewLine}{detail}";
        }

        private static string FormatValue(object value)
        {
            if (value == null)
            {
                return "null";
            }

            if (value is string s)
            {
                return $"\"{s}\"";
            }

            return value.ToString();
        }
    }
}
