[Setup]
AppName=NF Downloader
AppVersion=3.1.0
AppPublisher=mps
DefaultDirName={code:GetDefaultDir}
DefaultGroupName=NFdownload
OutputBaseFilename=NF-downloader-setup-3.1.0
PrivilegesRequired=admin
Compression=lzma
SolidCompression=yes
WizardStyle=modern
UninstallDisplayIcon={app}\NF Downloader.exe
ArchitecturesInstallIn64BitMode=x64
SetupIconFile=icon.ico

[Languages]
Name: "english"; MessagesFile: "compiler:Default.isl"
Name: "hebrew"; MessagesFile: "compiler:Languages\Hebrew.isl"

[Tasks]
Name: "desktopicon"; Description: "{cm:CreateDesktopIcon}"; GroupDescription: "{cm:AdditionalIcons}";

[Files]
; הערה: אם תיקיית המקור במחשב שלך שונתה מ-NFmp3Downloader לשם אחר, יש לעדכן את נתיב ה-Source בהתאם.
Source: "release\NF Downloader\*"; DestDir: "{app}"; Flags: recursesubdirs createallsubdirs
Source: "src\main\resources\web\*"; DestDir: "{app}\web\"; Flags: recursesubdirs

[InstallDelete]
; מחיקת קובץ ה-EXE הישן וקיצורי הדרך שלו לפני תחילת ההתקנה של הגרסה החדשה
Type: files; Name: "{app}\NFmp3Downloader.exe"
Type: files; Name: "{group}\NFmp3Downloader.lnk"
Type: files; Name: "{autodesktop}\NFmp3Downloader.lnk"

[Icons]
Name: "{group}\NF Downloader"; Filename: "{app}\NF Downloader.exe"
Name: "{group}\{cm:UninstallProgram,NF Downloader}"; Filename: "{uninstallexe}"
Name: "{autodesktop}\NF Downloader"; Filename: "{app}\NF Downloader.exe"; Tasks: desktopicon

[Run]
Filename: "{app}\NF Downloader.exe"; Description: "{cm:LaunchProgram,NF Downloader}"; Flags: nowait postinstall skipifsilent

[Registry]
Root: HKA; Subkey: "Software\Classes\nfmp3downloader"; ValueType: string; ValueName: ""; ValueData: "URL:NFmp3Downloader Protocol"; Flags: uninsdeletekey
Root: HKA; Subkey: "Software\Classes\nfmp3downloader"; ValueType: string; ValueName: "URL Protocol"; ValueData: ""
Root: HKA; Subkey: "Software\Classes\nfmp3downloader\shell\open\command"; ValueType: string; ValueName: ""; ValueData: """{app}\NF Downloader.exe"" ""--protocol-launch"""

[UninstallDelete]
Type: filesandordirs; Name: "{userappdata}\NFmp3Downloader"
Type: filesandordirs; Name: "{userappdata}\NF Downloader"

[Code]
function GetDefaultDir(Param: String): String;
begin
  if IsAdminInstallMode() then
    Result := ExpandConstant('{autopf}\NFmp3Downloader')
  else
    Result := ExpandConstant('{localappdata}\NFmp3Downloader');
end;