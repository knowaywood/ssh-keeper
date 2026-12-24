; A replaced main executable alone does not mean Setup reached the end.
!macro NSIS_HOOK_POSTINSTALL
  Push $0
  ClearErrors
  FileOpen $0 "$INSTDIR\ssh-keeper-installed.version" w
  IfErrors ssh_keeper_receipt_done
  FileWrite $0 "${VERSION}"
  FileClose $0
  ssh_keeper_receipt_done:
  Pop $0
!macroend

!macro NSIS_HOOK_PREUNINSTALL
  Delete "$INSTDIR\ssh-keeper-installed.version"
!macroend
