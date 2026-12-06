// SPDX-License-Identifier: MPL-2.0
// Thin Windows driver selection/binding. No adapter protocol or diagnostic commands.
public sealed class NanoProviderSelection
{
    public const string OemPath = @"C:\ProgramData\VCX\Apps\PASSTHRU\VCXPT32.dll";
    public readonly string Provider, Root, Dll, Sha256, ConfigSha256;
    NanoProviderSelection(string provider, string root, string dll, string sha, string configSha)
    { Provider = provider; Root = root; Dll = dll; Sha256 = sha; ConfigSha256 = configSha; }
    public static string Hash(string path)
    {
        using (var file = System.IO.File.OpenRead(path))
        using (var hash = System.Security.Cryptography.SHA256.Create())
            return System.BitConverter.ToString(hash.ComputeHash(file)).Replace("-", "").ToLowerInvariant();
    }
    public static void RequireX86Dll(string path)
    {
        using (var r = new System.IO.BinaryReader(System.IO.File.OpenRead(path)))
        {
            if (r.BaseStream.Length < 88 || r.BaseStream.Length > 67108864 || r.ReadUInt16() != 0x5a4d)
                throw new System.IO.InvalidDataException("Invalid J2534 DLL image.");
            r.BaseStream.Position = 0x3c; int offset = r.ReadInt32();
            if (offset < 64 || offset > r.BaseStream.Length - 24)
                throw new System.IO.InvalidDataException("Invalid J2534 PE header.");
            r.BaseStream.Position = offset;
            if (r.ReadUInt32() != 0x4550 || r.ReadUInt16() != 0x14c)
                throw new System.IO.InvalidDataException("Nano requires the selected x86 J2534 DLL.");
            r.BaseStream.Position = offset + 22;
            if ((r.ReadUInt16() & 0x2000) == 0)
                throw new System.IO.InvalidDataException("Selected J2534 image is not a DLL.");
        }
    }
    public static NanoProviderSelection Create(string root, string provider)
    {
        if (provider != "openvcx" && provider != "vxdiag")
            throw new System.ArgumentException("Select an explicit Nano provider; automatic driver fallback is unavailable.");
        if (!System.IO.Path.IsPathRooted(root ?? "") || !System.Text.RegularExpressions.Regex.IsMatch(root ?? "", @"\A[A-Za-z]:[\\/]"))
            throw new System.ArgumentException("The application root must be an absolute Windows path.");
        root = System.IO.Path.GetFullPath(root);
        string dll = provider == "openvcx" ? System.IO.Path.Combine(root, @"adapter-drivers\OpenVCX\OpenVCX32.dll") : OemPath;
        RequireX86Dll(dll);
        string sha = Hash(dll);
        string configSha = null;
        if (provider == "openvcx")
        {
            string expected = System.IO.File.ReadAllText(dll + ".sha256").Trim();
            if (!System.Text.RegularExpressions.Regex.IsMatch(expected, @"\A[0-9a-fA-F]{64}\z") || !string.Equals(expected, sha, System.StringComparison.OrdinalIgnoreCase))
                throw new System.IO.InvalidDataException("Bundled OpenVCX driver does not match its pinned SHA-256.");
            string iniPath = System.IO.Path.Combine(System.IO.Path.GetDirectoryName(dll), "vcx_nano.ini");
            RequireClosedConfiguration(iniPath); configSha = Hash(iniPath);
        }
        return new NanoProviderSelection(provider, root, System.IO.Path.GetFullPath(dll), sha, configSha);
    }
    public static void RequireClosedConfiguration(string path)
    {
        if (new System.IO.FileInfo(path).Length > 65536) throw new System.IO.InvalidDataException("OpenVCX configuration is oversized.");
        string ini = System.IO.File.ReadAllText(path); bool device = false; int sections = 0, count = 0;
        foreach (string line in ini.Split('\n'))
        {
            string item = line.Trim();
            if (item.StartsWith(";", System.StringComparison.Ordinal) || item.StartsWith("#", System.StringComparison.Ordinal)) continue;
            if (item.StartsWith("[", System.StringComparison.Ordinal))
            {
                device = string.Equals(item, "[device]", System.StringComparison.OrdinalIgnoreCase);
                if (device) sections++;
                continue;
            }
            if (device && System.Text.RegularExpressions.Regex.IsMatch(item, @"\A(?:can_bus|kline_pin|periodic)\s*=", System.Text.RegularExpressions.RegexOptions.IgnoreCase))
                throw new System.IO.InvalidDataException("Research bus/pin overrides are unavailable in this preview.");
            if (!device || !System.Text.RegularExpressions.Regex.IsMatch(item, @"\Akeep_warm\s*=", System.Text.RegularExpressions.RegexOptions.IgnoreCase)) continue;
            count++;
            if (!System.Text.RegularExpressions.Regex.IsMatch(item, @"\Akeep_warm\s*=\s*0\s*\z", System.Text.RegularExpressions.RegexOptions.IgnoreCase))
                throw new System.IO.InvalidDataException("OpenVCX preview requires [device] keep_warm=0 for adapter release.");
        }
        if (sections != 1 || count != 1) throw new System.IO.InvalidDataException("OpenVCX configuration requires one [device] section and explicit keep_warm=0.");
    }
    public static NanoProviderSelection FromEnvironment()
    {
        var selected = Create(System.Environment.GetEnvironmentVariable("OPENSAAB_NANO_ROOT"), System.Environment.GetEnvironmentVariable("OPENSAAB_NANO_PROVIDER"));
        if (!string.Equals(selected.Dll, System.Environment.GetEnvironmentVariable("OPENSAAB_NANO_DRIVER"), System.StringComparison.OrdinalIgnoreCase)
            || !string.Equals(selected.Sha256, System.Environment.GetEnvironmentVariable("OPENSAAB_NANO_DRIVER_SHA256"), System.StringComparison.OrdinalIgnoreCase)
            || !string.Equals(selected.ConfigSha256 ?? "", System.Environment.GetEnvironmentVariable("OPENSAAB_NANO_CONFIG_SHA256") ?? "", System.StringComparison.OrdinalIgnoreCase))
            throw new System.IO.InvalidDataException("Nano provider path/hash changed. No alternative driver was selected.");
        return selected;
    }
    public void Apply(System.Diagnostics.ProcessStartInfo info)
    {
        info.EnvironmentVariables["OPENSAAB_NANO_PROVIDER"] = Provider;
        info.EnvironmentVariables["OPENSAAB_NANO_ROOT"] = Root;
        info.EnvironmentVariables["OPENSAAB_NANO_DRIVER"] = Dll;
        info.EnvironmentVariables["OPENSAAB_NANO_DRIVER_SHA256"] = Sha256;
        info.EnvironmentVariables["OPENSAAB_NANO_CONFIG_SHA256"] = ConfigSha256 ?? "";
        // Port selection remains with the driver. Never inherit a research bus/pin override.
        foreach (string key in new[] { "VCX_NANO_PORT", "VCX_NANO_STRICT", "VCX_NANO_VOLTAGE_POLICY", "VCX_NANO_LICENSE_REFRESH_MS" }) info.EnvironmentVariables.Remove(key);
    }
    public static void Clear(System.Diagnostics.ProcessStartInfo info)
    {
        foreach (string key in new[] { "OPENSAAB_NANO_PROVIDER", "OPENSAAB_NANO_ROOT", "OPENSAAB_NANO_DRIVER", "OPENSAAB_NANO_DRIVER_SHA256", "OPENSAAB_NANO_CONFIG_SHA256" }) info.EnvironmentVariables.Remove(key);
    }
    public static bool IsNanoFirmware(string firmware)
    {
        return System.Text.RegularExpressions.Regex.IsMatch(firmware ?? "", @"(?:\A|[ \t(])VCX-NANO(?=[ \t)]|\z)", System.Text.RegularExpressions.RegexOptions.IgnoreCase);
    }
    public const string FirmwareUnavailable = "OpenVCX Nano firmware transport is unavailable: Saab single-wire CAN has not been implemented and qualified for this driver.";
    public void RequireFirmwareTransport()
    { if (Provider == "openvcx") throw new System.InvalidOperationException(FirmwareUnavailable); }
}

public static class NanoJ2534Provider
{
    static readonly object Sync = new object();
    static readonly System.Collections.Generic.Dictionary<string, System.Delegate> Exports = new System.Collections.Generic.Dictionary<string, System.Delegate>();
    static System.IntPtr module; static System.IO.FileStream pinnedFile, pinnedConfig;
    [System.Runtime.InteropServices.DllImport("kernel32.dll", CharSet=System.Runtime.InteropServices.CharSet.Unicode, SetLastError=true)]
    static extern System.IntPtr LoadLibraryExW(string path, System.IntPtr reserved, uint flags);
    [System.Runtime.InteropServices.DllImport("kernel32.dll", CharSet=System.Runtime.InteropServices.CharSet.Ansi, ExactSpelling=true, SetLastError=true)]
    static extern System.IntPtr GetProcAddress(System.IntPtr handle, string name);
    [System.Runtime.InteropServices.DllImport("kernel32.dll", SetLastError=true)]
    [return: System.Runtime.InteropServices.MarshalAs(System.Runtime.InteropServices.UnmanagedType.Bool)]
    static extern bool FreeLibrary(System.IntPtr handle);
    public static T Export<T>(string name) where T : class
    {
        lock (Sync)
        {
            if (!System.Text.RegularExpressions.Regex.IsMatch(name ?? "", @"\APassThru(?:Open|Close|Connect|Disconnect|StartMsgFilter|StopMsgFilter|ReadMsgs|WriteMsgs|Ioctl|ReadVersion|GetLastError)\z"))
                throw new System.ArgumentException("Unexpected J2534 export.");
            System.Delegate cached;
            if (Exports.TryGetValue(name, out cached)) return (T)(object)cached;
            if (module == System.IntPtr.Zero)
            {
                if (System.IntPtr.Size != 4) throw new System.InvalidOperationException("Nano J2534 binding requires an x86 worker.");
                var selection = NanoProviderSelection.FromEnvironment();
                pinnedFile = new System.IO.FileStream(selection.Dll, System.IO.FileMode.Open, System.IO.FileAccess.Read, System.IO.FileShare.Read);
                try
                {
                    if (selection.Provider == "openvcx")
                    {
                        string config = System.IO.Path.Combine(System.IO.Path.GetDirectoryName(selection.Dll), "vcx_nano.ini");
                        pinnedConfig = new System.IO.FileStream(config, System.IO.FileMode.Open, System.IO.FileAccess.Read, System.IO.FileShare.Read);
                        NanoProviderSelection.RequireClosedConfiguration(config);
                        if (NanoProviderSelection.Hash(config) != selection.ConfigSha256) throw new System.IO.InvalidDataException("OpenVCX configuration changed before load.");
                    }
                    if (NanoProviderSelection.Hash(selection.Dll) != selection.Sha256) throw new System.IO.InvalidDataException("Selected Nano DLL changed before load.");
                    module = LoadLibraryExW(selection.Dll, System.IntPtr.Zero, 8);
                    if (module == System.IntPtr.Zero) throw new System.ComponentModel.Win32Exception(System.Runtime.InteropServices.Marshal.GetLastWin32Error(), "Could not load the explicitly selected Nano driver.");
                    System.Console.WriteLine("PROVIDER_BINDING provider=" + selection.Provider + " path=" + selection.Dll + " sha256=" + selection.Sha256);
                }
                catch { pinnedFile.Dispose(); pinnedFile = null; if (pinnedConfig != null) { pinnedConfig.Dispose(); pinnedConfig = null; } throw; }
            }
            var address = GetProcAddress(module, name);
            if (address == System.IntPtr.Zero) throw new System.EntryPointNotFoundException("Selected Nano driver is missing " + name + ". No fallback attempted.");
            var result = System.Runtime.InteropServices.Marshal.GetDelegateForFunctionPointer(address, typeof(T));
            Exports.Add(name, result); return (T)(object)result;
        }
    }
    public static bool Release()
    {
        lock (Sync)
        {
            bool acquired = module != System.IntPtr.Zero;
            bool ok = !acquired || FreeLibrary(module);
            if (ok) { module = System.IntPtr.Zero; Exports.Clear(); if (pinnedFile != null) { pinnedFile.Dispose(); pinnedFile = null; } if (pinnedConfig != null) { pinnedConfig.Dispose(); pinnedConfig = null; } }
            System.Console.WriteLine("PROVIDER_RELEASE owned_reference=" + (acquired ? "1" : "0") + " ok=" + (ok ? "1" : "0"));
            return ok;
        }
    }
}
