package com.geminiworkspace.pioverlay.shizuku;

interface IShellUserService {
    void destroy() = 16777114;
    String exec(String command) = 1;
}
