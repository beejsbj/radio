# The two commands call-locked-proof.sh ran before T-241 fixed their quoting (as of 76467ec), as a
# library for test-private-files.sh's LIB: the same names as private-files.sh, the old bodies.
# `LIB=app/proof/fixtures/old-private-files.sh app/proof/test-private-files.sh` fails 30 of 35 checks.
private_files_summary() { "${adb[@]}" shell run-as "$package" sh -c 'du -sk files/models 2>/dev/null; ls files 2>/dev/null' || true; }
check_no_audio_files() { "${adb[@]}" shell run-as "$package" sh -c 'find files cache -type f 2>/dev/null | grep -Ei "\.(wav|pcm|mp3|m4a|ogg|opus|aac|amr|3gp)$" || echo "no audio files"'; }
