// SPDX-License-Identifier: MPL-2.0
using System;
using System.Reflection;
static class ProgramIdentity
{
    public static string Version {get{
        var value=(AssemblyInformationalVersionAttribute)Attribute.GetCustomAttribute(typeof(ProgramIdentity).Assembly,typeof(AssemblyInformationalVersionAttribute));
        if(value==null||String.IsNullOrEmpty(value.InformationalVersion))throw new InvalidOperationException("Packaged preview identity is missing.");
        return value.InformationalVersion;
    }}
    public static string DisplayName {get{return "OpenSAAB "+Version+" x86_64";}}
}
