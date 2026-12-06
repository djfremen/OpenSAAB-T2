// SPDX-License-Identifier: MPL-2.0
using System;
using System.Diagnostics;
using System.IO;
static class NanoProviderTests
{
    static void Need(bool value, string message) { if (!value) throw new Exception("Nano binding: " + message); }
    static void Reject(Action action, string message)
    {
        bool rejected = false;
        try { action(); } catch (ArgumentException) { rejected = true; } catch (IOException) { rejected = true; } catch (InvalidDataException) { rejected = true; } catch (InvalidOperationException) { rejected = true; }
        Need(rejected, message);
    }
    public static int Run()
    {
        int checks = 0;
        foreach (string value in new[] { "1.9.4.2 VCX-NANO", "1.9.4.2 (VCX-NANO 2020-09-08)", "vcx-nano" })
        { Need(NanoProviderSelection.IsNanoFirmware(value), "actual identity formats"); checks++; }
        foreach (string value in new[] { null, "CH343", "VCX-NANO-OTHER", "NOTVCX-NANO", "VCX NANO", "(VCX-NANO-OTHER)" })
        { Need(!NanoProviderSelection.IsNanoFirmware(value), "model lookalike"); checks++; }
        Reject(() => TransportPlan.Arguments("chipsoft-pro", "COM1", WindowsTransport.OpenVcxJ2534), "provider cannot select another adapter"); checks++;
        Need(TransportPlan.Arguments("nano", null, WindowsTransport.OpenVcxJ2534).EndsWith("--candi-j2534-adapter nano"), "shared helper protocol preserved"); checks++;
        Reject(() => TransportPlan.RequireFirmwareTransport(true, WindowsTransport.OpenVcxJ2534), "OpenVCX firmware blocked"); checks++;
        TransportPlan.RequireFirmwareTransport(false, WindowsTransport.OpenVcxJ2534);
        TransportPlan.RequireFirmwareTransport(true, WindowsTransport.VendorJ2534); checks++;
        Reject(() => SessionMode.Arguments(true, WindowsTransport.OpenVcxJ2534, ChipsoftSessionMode.Seeds), "no seeds through OpenVCX"); checks++;
        Reject(() => NanoProviderSelection.Create(@"C:\candidate", "unknown"), "unknown provider never falls back"); checks++;
        Reject(() => NanoProviderSelection.Create("relative", "openvcx"), "relative DLL root rejected"); checks++;
        var info = new ProcessStartInfo(); info.EnvironmentVariables["OPENSAAB_NANO_PROVIDER"] = "inherited";
        info.EnvironmentVariables["OPENSAAB_NANO_DRIVER"] = "untrusted"; NanoProviderSelection.Clear(info);
        Need(!info.EnvironmentVariables.ContainsKey("OPENSAAB_NANO_PROVIDER") && !info.EnvironmentVariables.ContainsKey("OPENSAAB_NANO_DRIVER"), "unrelated children clear stale binding"); checks++;
        string temp = Path.Combine(Path.GetTempPath(), "opensaab-provider-" + Guid.NewGuid().ToString("N"));
        Directory.CreateDirectory(temp);
        try
        {
            string dll = Path.Combine(temp, "test.dll"), ini = Path.Combine(temp, "vcx_nano.ini");
            byte[] image = new byte[96]; image[0] = 0x4d; image[1] = 0x5a; image[60] = 64;
            image[64] = 0x50; image[65] = 0x45; image[68] = 0x4c; image[69] = 1; image[87] = 0x20;
            File.WriteAllBytes(dll, image); NanoProviderSelection.RequireX86Dll(dll); checks++;
            image[68] = 0x64; image[69] = 0x86; File.WriteAllBytes(dll, image);
            Reject(() => NanoProviderSelection.RequireX86Dll(dll), "x64 rejected"); checks++;
            image[68] = 0x4c; image[69] = 1; image[87] = 0; File.WriteAllBytes(dll, image);
            Reject(() => NanoProviderSelection.RequireX86Dll(dll), "executable rejected"); checks++;
            File.WriteAllText(ini, "[device]\r\nkeep_warm=0\r\n"); NanoProviderSelection.RequireClosedConfiguration(ini); checks++;
            foreach (string text in new[] { "keep_warm=0", "[other]\nkeep_warm=0", "[device]\nkeep_warm=1", "[device]\nkeep_warm=0\nkeep_warm=1", "[device]\nkeep_warm=0\n[device]\nkeep_warm=0" })
            { File.WriteAllText(ini, text); Reject(() => NanoProviderSelection.RequireClosedConfiguration(ini), "configuration cannot retain adapter"); checks++; }
            // Actual Windows path semantics qualify the full portable-package selector.
            if (Path.DirectorySeparatorChar == '\\')
            {
                string folder = Path.Combine(temp, @"adapter-drivers\OpenVCX"); Directory.CreateDirectory(folder);
                string providerDll = Path.Combine(folder, "OpenVCX32.dll"); image[87] = 0x20; File.WriteAllBytes(providerDll, image);
                string hash = NanoProviderSelection.Hash(providerDll); File.WriteAllText(providerDll + ".sha256", hash);
                File.WriteAllText(Path.Combine(folder, "vcx_nano.ini"), "[device]\nkeep_warm=0\n");
                var selected = NanoProviderSelection.Create(temp, "openvcx");
                Need(selected.Provider == "openvcx" && selected.Sha256 == hash && selected.Dll == providerDll, "exact private driver selected"); checks++;
                selected.Apply(info); Need(info.EnvironmentVariables["OPENSAAB_NANO_DRIVER"] == providerDll, "same validated path reaches children"); checks++;
                Reject(() => selected.RequireFirmwareTransport(), "provider itself blocks firmware"); checks++;
                File.WriteAllText(providerDll + ".sha256", new string('0', 64));
                Reject(() => NanoProviderSelection.Create(temp, "openvcx"), "changed pin rejects without OEM fallback"); checks++;
            }
        }
        finally { Directory.Delete(temp, true); }
        return checks;
    }
}
