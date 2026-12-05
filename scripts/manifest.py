p = 'android/app/src/main/AndroidManifest.xml'
s = open(p, encoding='utf-8').read()
perms = [
    'android.permission.READ_EXTERNAL_STORAGE" android:maxSdkVersion="32',
    'android.permission.WRITE_EXTERNAL_STORAGE" android:maxSdkVersion="29',
    'android.permission.MANAGE_EXTERNAL_STORAGE" tools:ignore="ScopedStorage',
    'android.permission.QUERY_ALL_PACKAGES" tools:ignore="QueryAllPackagesPermission',
    'android.permission.PACKAGE_USAGE_STATS" tools:ignore="ProtectedPermissions',
    'android.permission.KILL_BACKGROUND_PROCESSES',
    'android.permission.REQUEST_DELETE_PACKAGES',
]
block = ''.join('    <uses-permission android:name="%s"/>\n' % x for x in perms)
if 'MANAGE_EXTERNAL_STORAGE' not in s:
    s = s.replace('<manifest ', '<manifest xmlns:tools="http://schemas.android.com/tools" ', 1)
    s = s.replace('<application', block + '    <application android:requestLegacyExternalStorage="true"', 1)
open(p, 'w', encoding='utf-8').write(s)
assert 'MANAGE_EXTERNAL_STORAGE' in s and 'requestLegacyExternalStorage' in s
