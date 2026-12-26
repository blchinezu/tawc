# Easy Effects and the plugins behind its effects. lsp: compressor, gate,
# limiter, equalizer; calf: deesser, exciter, bass enhancer, reverb; mda:
# loudness; deepfilternet: the stronger noise reduction (not in Debian).
packages=(easyeffects lsp-plugins-lv2 calf mda.lv2 deepfilternet-ladspa)
tawc_install "${packages[@]}"
# The maximizer's plugin; Arch Linux ARM doesn't have it.
if pacman -Si zam-plugins-lv2 >/dev/null 2>&1; then tawc_install zam-plugins-lv2; fi
# Its BLAS needs libgfortran, which TAWC told pacman to skip in distros made
# before 1.47.0.
if ! compgen -G '/usr/lib/libgfortran.so.*' >/dev/null; then
    sed -i '/^NoExtract = usr\/lib\/libgfortran\.so\*$/d' /etc/pacman.conf
    pacman -S --noconfirm "$(pacman -Si libgfortran >/dev/null 2>&1 && echo libgfortran || echo gcc-libs)"
fi
. ./wrapper.sh
