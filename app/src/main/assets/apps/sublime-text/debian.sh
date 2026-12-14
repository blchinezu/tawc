# Sublime Text from Sublime HQ's apt repo (arm64 and amd64). It links
# libGL.so.1 without depending on a package that has it.
tawc_apt_repo sublime-text https://download.sublimetext.com/sublimehq-pub.gpg 'Types: deb
URIs: https://download.sublimetext.com/
Suites: apt/stable/'
tawc_install sublime-text libgl1
