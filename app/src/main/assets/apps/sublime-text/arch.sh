# Sublime Text from Sublime HQ's pacman repo (aarch64 and x86_64). It links
# libGL.so.1 without depending on a package that has it.
tawc_pacman_repo sublime-text https://download.sublimetext.com/sublimehq-pub.gpg "[sublime-text]
Server = https://download.sublimetext.com/arch/stable/$(tawc_arch)"
tawc_install sublime-text libglvnd
