package org.nocturne.ddos;

import org.apache.commons.codec.digest.DigestUtils;
import org.apache.commons.lang3.RandomStringUtils;
import org.apache.log4j.Logger;
import org.nocturne.util.StringUtil;

import javax.servlet.*;
import javax.servlet.http.Cookie;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import javax.servlet.http.HttpSession;
import java.io.IOException;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.text.SimpleDateFormat;
import java.util.*;
import java.util.concurrent.TimeUnit;

@SuppressWarnings("unused")
public class PowFilter implements Filter {
    private static final Logger logger = Logger.getLogger(PowFilter.class);

    private static final String X_REAL_IP = "X-Real-IP";

    private static final boolean logging = System.getProperty("PowFilter.logging", "false").equals("true");

    private static final Random RANDOM = new SecureRandom(Long.toString(System.nanoTime()
            ^ System.currentTimeMillis()
            ^ Runtime.getRuntime().freeMemory()).getBytes(StandardCharsets.UTF_8));

    private static final List<RequestFilter> REQUEST_FILTERS = new ArrayList<>();

    private static final ThreadLocal<String> rayIdLocal = new ThreadLocal<>();

    @Override
    public void init(FilterConfig filterConfig) {
        // No operations.
    }

    @Override
    public void destroy() {
        // No operations.
    }

    private void info(String message) {
        if (logging) {
            message = "PowFilter: powRayId=" + rayIdLocal.get() + ": " + message;
            logger.info(message);

            String print = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss").format(new Date()) + ": " + message;
            System.out.println(print);
            System.err.println(print);
        }
    }

    @Override
    public void doFilter(ServletRequest request, ServletResponse response,
                         FilterChain chain) throws IOException, ServletException {
        if (request instanceof HttpServletRequest && response instanceof HttpServletResponse) {
            HttpServletRequest httpServletRequest = (HttpServletRequest) request;
            HttpServletResponse httpServletResponse = (HttpServletResponse) response;

            String rayId = RandomStringUtils.randomAlphanumeric(8);
            rayIdLocal.set(rayId);

            info("Starting processing request [uri=" + httpServletRequest.getRequestURI()
                    + ", url=" + httpServletRequest.getRequestURL()
                    + ", query=" + httpServletRequest.getQueryString()
                    + ", ip=" + getIp(httpServletRequest) + "].");

            if (logging) {
                info("Headers:");
                Enumeration<String> headerNames = httpServletRequest.getHeaderNames();
                while (headerNames.hasMoreElements()) {
                    String headerName = headerNames.nextElement();
                    info("    " + headerName + ": " + httpServletRequest.getHeader(headerName));
                }

                HttpSession session = httpServletRequest.getSession(true);
                if (session != null) {
                    info("Session attributes:");
                    Enumeration<String> attributeNames = session.getAttributeNames();
                    while (attributeNames.hasMoreElements()) {
                        String attributeName = attributeNames.nextElement();
                        info("    " + attributeName + ": " + session.getAttribute(attributeName));
                    }
                }

                info("Cookies:");
                Cookie[] cookies = httpServletRequest.getCookies();
                if (cookies != null) {
                    for (Cookie cookie : cookies) {
                        info("    " + cookie.getName() + ": " + cookie.getValue());
                    }
                }
            }

            for (RequestFilter requestFilter : REQUEST_FILTERS) {
                Integer verdict = requestFilter.filter(httpServletRequest);
                info("Request filter " + requestFilter.getClass().getSimpleName() + " returned " + verdict + ".");

                if (verdict != null) {
                    if (verdict == 0) {
                        info("Do 'chain.doFilter(request, response);' and return.");
                        chain.doFilter(request, response);
                    } else {
                        info("Send error " + verdict + " and return.");
                        httpServletResponse.sendError(verdict);
                    }
                    return;
                }
            }

            doInternalFilter(httpServletRequest, httpServletResponse, chain);
        } else {
            chain.doFilter(request, response);
        }
    }

    private static String getIp(HttpServletRequest httpRequest) {
        String ip = httpRequest.getHeader(X_REAL_IP);
        if (StringUtil.isNotEmpty(ip)) {
            return ip;
        } else {
            return httpRequest.getRemoteAddr();
        }
    }

    private static String getUserAgent(HttpServletRequest httpRequest) {
        return httpRequest.getHeader("User-Agent");
    }

    private static String getRequestFingerprint(HttpServletRequest request) {
        return "#" + getIp(request) + "!" + getUserAgent(request);
    }

    private void doInternalFilter(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws IOException, ServletException {
        HttpSession session = request.getSession();

        String secret = (String) session.getAttribute("secret");
        String sha = (String) session.getAttribute("sha");
        String requestFingerprint = getRequestFingerprint(request);

        info("sessionId= " + session.getId()
                + ", secret=" + secret
                + ", sha=" + sha
                + ", requestFingerprint=" + requestFingerprint + ".");

        if (StringUtil.isEmpty(secret)
                || StringUtil.isEmpty(sha)
                || !sha.equals(DigestUtils.sha1Hex(secret + requestFingerprint))) {
            secret = nextSecret();
            session.setAttribute("secret", secret);
            sha = DigestUtils.sha1Hex(secret + requestFingerprint);
            session.setAttribute("sha", sha);
            info("If empty case: secret=" + secret + ", sha=" + sha + ".");
        }

        String half = sha.substring(0, 20);
        String cookie = null;
        if (request.getCookies() != null) {
            for (Cookie c : request.getCookies()) {
                if (c.getName().equals("pow")) {
                    cookie = c.getValue();
                    break;
                }
            }
        }

        info("half=" + half + ", cookie=" + cookie + ".");

        if (cookie != null && cookie.equals(sha)) {
            info("cookie != null && cookie.equals(sha).");
            chain.doFilter(request, response);
        } else if (cookie != null && isResult(cookie, half)) {
            info("cookie != null && isResult(cookie, half): cookie=" + cookie + ", half=" + half + ".");
            Cookie powCookie = new Cookie("pow", sha);
            powCookie.setPath("/");
            powCookie.setMaxAge((int) TimeUnit.DAYS.toSeconds(1));
            response.addCookie(powCookie);
            info("Set-Cookie: pow=" + sha + ".");
            chain.doFilter(request, response);
        } else {
            info("else case: cookie=" + cookie + ", half=" + half + ".");
            Cookie powCookie = new Cookie("pow", half);
            powCookie.setPath("/");
            powCookie.setMaxAge((int) TimeUnit.DAYS.toSeconds(1));
            response.addCookie(powCookie);
            response.setContentType("text/html");
            response.setHeader("Cache-Control", "no-store");
            printResponse(response, "GET".equals(request.getMethod()));
            info("writer.flush(), Set-Cookie: pow=" + half + ".");
        }
    }

    private static void printResponse(HttpServletResponse response, boolean isGet) throws IOException {
        PrintWriter writer = response.getWriter();
        writer.println("<style>\n" +
                "p {\n" +
                "    height: 100vh;\n" +
                "    display: flex;\n" +
                "    justify-content: center;\n" +
                "    align-items: center;\n" +
                "}\n" +
                "</style>\n<p>Please wait. Your browser is being checked. It may take a few seconds...</p>");
        writer.println("<script>");
        writer.println("(function (isGet) {");
        writer.println(getObfuscatedJsCode());
//        writer.println(getJsCode());
        writer.println("})(" + isGet + ");");
        writer.println("</script>");
        writer.flush();
    }

    private boolean isResult(String cookie, String halfSecret) {
        if (StringUtil.isNotEmpty(cookie) && cookie.endsWith("_" + halfSecret)) {
            String hash = DigestUtils.sha1Hex(cookie);
            return hash.startsWith("0000");
        } else {
            return false;
        }
    }

    private synchronized static String nextSecret() {
        StringBuilder result = new StringBuilder();
        for (int i = 0; i < 4; i++) {
            result.append(RANDOM.nextInt());
        }
        return DigestUtils.sha1Hex(result.toString());
    }

    // Generated from getJsCode() with javascript-obfuscator 4.1.1 --seed 1 --rename-globals true
    // --string-array-threshold 1 --split-strings true --split-strings-chunk-length 3
    private static String getObfuscatedJsCode() {
        return "function a0_0x4b01(){var _0x334650=['000','sub','set',';pa','cha','owe','mCh','lac','ire','8ZnFAts','137715PusFtc','exp','gth','Tim','kie','get','ode','ind','eSt','1134567jrtcFz','4901015RDyHCW','toL','rCo','rep','rCa','3072loRqjV','toS','exO','tri','spl','rel','str','1247625ujXeYB','hre','pow','oad','coo','toU','TCS','len','rAt','deA','1805632luqIiB','th=','fro','ate','3805SHJDGh','arC','ing','pus','212220TgzQMj'];a0_0x4b01=function(){return _0x334650;};return a0_0x4b01();}function a0_0x1daf(_0x42f22e,_0x430ac1){var _0x4b01c0=a0_0x4b01();return a0_0x1daf=function(_0x1daf66,_0x584eaa){_0x1daf66=_0x1daf66-0xc7;var _0x3474cd=_0x4b01c0[_0x1daf66];return _0x3474cd;},a0_0x1daf(_0x42f22e,_0x430ac1);}(function(_0x4b8182,_0x3acaae){var _0xc3323e=a0_0x1daf,_0x4e9238=_0x4b8182();while(!![]){try{var _0x15325c=-parseInt(_0xc3323e(0xd0))/0x1+parseInt(_0xc3323e(0xf8))/0x2+parseInt(_0xc3323e(0xe6))/0x3*(parseInt(_0xc3323e(0xcf))/0x4)+-parseInt(_0xc3323e(0xf4))/0x5*(-parseInt(_0xc3323e(0xdf))/0x6)+-parseInt(_0xc3323e(0xda))/0x7+parseInt(_0xc3323e(0xf0))/0x8+-parseInt(_0xc3323e(0xd9))/0x9;if(_0x15325c===_0x3acaae)break;else _0x4e9238['push'](_0x4e9238['shift']());}catch(_0x55d2a6){_0x4e9238['push'](_0x4e9238['shift']());}}}(a0_0x4b01,0x8fdd9));function a0_0x4ffaed(_0xc2dc89){var _0x1bf6de=a0_0x1daf;function _0x3c0187(_0x41f4fb,_0x548a58){return _0x41f4fb<<_0x548a58|_0x41f4fb>>>0x20-_0x548a58;}function _0x91c4a0(_0xd65a81){var _0x2ecd7b=a0_0x1daf,_0x52be60='',_0x5e5541,_0x1f7507,_0x1ddcbb;for(_0x5e5541=0x0;_0x5e5541<=0x6;_0x5e5541+=0x2){_0x1f7507=_0xd65a81>>>_0x5e5541*0x4+0x4&0xf,_0x1ddcbb=_0xd65a81>>>_0x5e5541*0x4&0xf,_0x52be60+=_0x1f7507[_0x2ecd7b(0xe0)+_0x2ecd7b(0xe2)+'ng'](0x10)+_0x1ddcbb[_0x2ecd7b(0xe0)+_0x2ecd7b(0xe2)+'ng'](0x10);}return _0x52be60;}function _0xd60ca8(_0x1b1e0a){var _0x5811ee=a0_0x1daf,_0x3535b8='',_0x45b700,_0x1ca559;for(_0x45b700=0x7;_0x45b700>=0x0;_0x45b700--){_0x1ca559=_0x1b1e0a>>>_0x45b700*0x4&0xf,_0x3535b8+=_0x1ca559[_0x5811ee(0xe0)+_0x5811ee(0xe2)+'ng'](0x10);}return _0x3535b8;}function _0x363a25(_0x1e8337){var _0x124def=a0_0x1daf;_0x1e8337=_0x1e8337[_0x124def(0xdd)+_0x124def(0xcd)+'e'](/\\r\\n/g,'\\x0a');var _0x4fa828='';for(var _0x4475a2=0x0;_0x4475a2<_0x1e8337[_0x124def(0xed)+_0x124def(0xd2)];_0x4475a2++){var _0x322867=_0x1e8337[_0x124def(0xca)+_0x124def(0xdc)+_0x124def(0xef)+'t'](_0x4475a2);if(_0x322867<0x80)_0x4fa828+=String[_0x124def(0xf2)+_0x124def(0xcc)+_0x124def(0xf5)+_0x124def(0xd6)](_0x322867);else _0x322867>0x7f&&_0x322867<0x800?(_0x4fa828+=String[_0x124def(0xf2)+_0x124def(0xcc)+_0x124def(0xf5)+_0x124def(0xd6)](_0x322867>>0x6|0xc0),_0x4fa828+=String[_0x124def(0xf2)+_0x124def(0xcc)+_0x124def(0xf5)+_0x124def(0xd6)](_0x322867&0x3f|0x80)):(_0x4fa828+=String[_0x124def(0xf2)+_0x124def(0xcc)+_0x124def(0xf5)+_0x124def(0xd6)](_0x322867>>0xc|0xe0),_0x4fa828+=String[_0x124def(0xf2)+_0x124def(0xcc)+_0x124def(0xf5)+_0x124def(0xd6)](_0x322867>>0x6&0x3f|0x80),_0x4fa828+=String[_0x124def(0xf2)+_0x124def(0xcc)+_0x124def(0xf5)+_0x124def(0xd6)](_0x322867&0x3f|0x80));}return _0x4fa828;}var _0x510be4,_0x2a573e,_0x32183c,_0x2cb3b8=new Array(0x50),_0x2bea1b=0x67452301,_0x51fbe4=0xefcdab89,_0x5b076b=0x98badcfe,_0x513245=0x10325476,_0x4f01c0=0xc3d2e1f0,_0x4c7354,_0x5e98d7,_0x1b74b5,_0x28f2e8,_0x3e3f16,_0x433870;_0xc2dc89=_0x363a25(_0xc2dc89);var _0x5b35a6=_0xc2dc89[_0x1bf6de(0xed)+_0x1bf6de(0xd2)],_0x46fbf9=new Array();for(_0x2a573e=0x0;_0x2a573e<_0x5b35a6-0x3;_0x2a573e+=0x4){_0x32183c=_0xc2dc89[_0x1bf6de(0xca)+_0x1bf6de(0xdc)+_0x1bf6de(0xef)+'t'](_0x2a573e)<<0x18|_0xc2dc89[_0x1bf6de(0xca)+_0x1bf6de(0xdc)+_0x1bf6de(0xef)+'t'](_0x2a573e+0x1)<<0x10|_0xc2dc89[_0x1bf6de(0xca)+_0x1bf6de(0xdc)+_0x1bf6de(0xef)+'t'](_0x2a573e+0x2)<<0x8|_0xc2dc89[_0x1bf6de(0xca)+_0x1bf6de(0xdc)+_0x1bf6de(0xef)+'t'](_0x2a573e+0x3),_0x46fbf9[_0x1bf6de(0xf7)+'h'](_0x32183c);}switch(_0x5b35a6%0x4){case 0x0:_0x2a573e=0x80000000;break;case 0x1:_0x2a573e=_0xc2dc89[_0x1bf6de(0xca)+_0x1bf6de(0xdc)+_0x1bf6de(0xef)+'t'](_0x5b35a6-0x1)<<0x18|0x800000;break;case 0x2:_0x2a573e=_0xc2dc89[_0x1bf6de(0xca)+_0x1bf6de(0xdc)+_0x1bf6de(0xef)+'t'](_0x5b35a6-0x2)<<0x18|_0xc2dc89[_0x1bf6de(0xca)+_0x1bf6de(0xdc)+_0x1bf6de(0xef)+'t'](_0x5b35a6-0x1)<<0x10|0x8000;break;case 0x3:_0x2a573e=_0xc2dc89[_0x1bf6de(0xca)+_0x1bf6de(0xdc)+_0x1bf6de(0xef)+'t'](_0x5b35a6-0x3)<<0x18|_0xc2dc89[_0x1bf6de(0xca)+_0x1bf6de(0xdc)+_0x1bf6de(0xef)+'t'](_0x5b35a6-0x2)<<0x10|_0xc2dc89[_0x1bf6de(0xca)+_0x1bf6de(0xdc)+_0x1bf6de(0xef)+'t'](_0x5b35a6-0x1)<<0x8|0x80;break;}_0x46fbf9[_0x1bf6de(0xf7)+'h'](_0x2a573e);while(_0x46fbf9[_0x1bf6de(0xed)+_0x1bf6de(0xd2)]%0x10!=0xe)_0x46fbf9[_0x1bf6de(0xf7)+'h'](0x0);_0x46fbf9[_0x1bf6de(0xf7)+'h'](_0x5b35a6>>>0x1d),_0x46fbf9[_0x1bf6de(0xf7)+'h'](_0x5b35a6<<0x3&0xffffffff);for(_0x510be4=0x0;_0x510be4<_0x46fbf9[_0x1bf6de(0xed)+_0x1bf6de(0xd2)];_0x510be4+=0x10){for(_0x2a573e=0x0;_0x2a573e<0x10;_0x2a573e++)_0x2cb3b8[_0x2a573e]=_0x46fbf9[_0x510be4+_0x2a573e];for(_0x2a573e=0x10;_0x2a573e<=0x4f;_0x2a573e++)_0x2cb3b8[_0x2a573e]=_0x3c0187(_0x2cb3b8[_0x2a573e-0x3]^_0x2cb3b8[_0x2a573e-0x8]^_0x2cb3b8[_0x2a573e-0xe]^_0x2cb3b8[_0x2a573e-0x10],0x1);_0x4c7354=_0x2bea1b,_0x5e98d7=_0x51fbe4,_0x1b74b5=_0x5b076b,_0x28f2e8=_0x513245,_0x3e3f16=_0x4f01c0;for(_0x2a573e=0x0;_0x2a573e<=0x13;_0x2a573e++){_0x433870=_0x3c0187(_0x4c7354,0x5)+(_0x5e98d7&_0x1b74b5|~_0x5e98d7&_0x28f2e8)+_0x3e3f16+_0x2cb3b8[_0x2a573e]+0x5a827999&0xffffffff,_0x3e3f16=_0x28f2e8,_0x28f2e8=_0x1b74b5,_0x1b74b5=_0x3c0187(_0x5e98d7,0x1e),_0x5e98d7=_0x4c7354,_0x4c7354=_0x433870;}for(_0x2a573e=0x14;_0x2a573e<=0x27;_0x2a573e++){_0x433870=_0x3c0187(_0x4c7354,0x5)+(_0x5e98d7^_0x1b74b5^_0x28f2e8)+_0x3e3f16+_0x2cb3b8[_0x2a573e]+0x6ed9eba1&0xffffffff,_0x3e3f16=_0x28f2e8,_0x28f2e8=_0x1b74b5,_0x1b74b5=_0x3c0187(_0x5e98d7,0x1e),_0x5e98d7=_0x4c7354,_0x4c7354=_0x433870;}for(_0x2a573e=0x28;_0x2a573e<=0x3b;_0x2a573e++){_0x433870=_0x3c0187(_0x4c7354,0x5)+(_0x5e98d7&_0x1b74b5|_0x5e98d7&_0x28f2e8|_0x1b74b5&_0x28f2e8)+_0x3e3f16+_0x2cb3b8[_0x2a573e]+0x8f1bbcdc&0xffffffff,_0x3e3f16=_0x28f2e8,_0x28f2e8=_0x1b74b5,_0x1b74b5=_0x3c0187(_0x5e98d7,0x1e),_0x5e98d7=_0x4c7354,_0x4c7354=_0x433870;}for(_0x2a573e=0x3c;_0x2a573e<=0x4f;_0x2a573e++){_0x433870=_0x3c0187(_0x4c7354,0x5)+(_0x5e98d7^_0x1b74b5^_0x28f2e8)+_0x3e3f16+_0x2cb3b8[_0x2a573e]+0xca62c1d6&0xffffffff,_0x3e3f16=_0x28f2e8,_0x28f2e8=_0x1b74b5,_0x1b74b5=_0x3c0187(_0x5e98d7,0x1e),_0x5e98d7=_0x4c7354,_0x4c7354=_0x433870;}_0x2bea1b=_0x2bea1b+_0x4c7354&0xffffffff,_0x51fbe4=_0x51fbe4+_0x5e98d7&0xffffffff,_0x5b076b=_0x5b076b+_0x1b74b5&0xffffffff,_0x513245=_0x513245+_0x28f2e8&0xffffffff,_0x4f01c0=_0x4f01c0+_0x3e3f16&0xffffffff;}var _0x433870=_0xd60ca8(_0x2bea1b)+_0xd60ca8(_0x51fbe4)+_0xd60ca8(_0x5b076b)+_0xd60ca8(_0x513245)+_0xd60ca8(_0x4f01c0);return _0x433870[_0x1bf6de(0xdb)+_0x1bf6de(0xcb)+_0x1bf6de(0xde)+'se']();}function a0_0x394c39(_0x3e4664){var _0x3be992=a0_0x1daf;let _0x30b9c9=_0x3e4664+'=',_0x5796c2=decodeURIComponent(document[_0x3be992(0xea)+_0x3be992(0xd4)]),_0x1d968e=_0x5796c2[_0x3be992(0xe3)+'it'](';');for(let _0x59af8d=0x0;_0x59af8d<_0x1d968e[_0x3be992(0xed)+_0x3be992(0xd2)];_0x59af8d++){let _0x4a1700=_0x1d968e[_0x59af8d];while(_0x4a1700[_0x3be992(0xca)+_0x3be992(0xee)](0x0)=='\\x20'){_0x4a1700=_0x4a1700[_0x3be992(0xc7)+_0x3be992(0xe5)+_0x3be992(0xf6)](0x1);}if(_0x4a1700[_0x3be992(0xd7)+_0x3be992(0xe1)+'f'](_0x30b9c9)==0x0)return _0x4a1700[_0x3be992(0xc7)+_0x3be992(0xe5)+_0x3be992(0xf6)](_0x30b9c9[_0x3be992(0xed)+_0x3be992(0xd2)],_0x4a1700[_0x3be992(0xed)+_0x3be992(0xd2)]);}return'';}function a0_0x1b61a2(_0x53c4d6,_0x2aa842,_0x3b2d57){var _0x309542=a0_0x1daf;const _0xcb6dd7=new Date();_0xcb6dd7[_0x309542(0xc8)+_0x309542(0xd3)+'e'](_0xcb6dd7[_0x309542(0xd5)+_0x309542(0xd3)+'e']()+_0x3b2d57*0x18*0x3c*0x3c*0x3e8);let _0x1b496b=_0x309542(0xd1)+_0x309542(0xce)+'s='+_0xcb6dd7[_0x309542(0xeb)+_0x309542(0xec)+_0x309542(0xe2)+'ng']();document[_0x309542(0xea)+_0x309542(0xd4)]=_0x53c4d6+'='+_0x2aa842+';'+_0x1b496b+(_0x309542(0xc9)+_0x309542(0xf1)+'/');}setTimeout(function(){var _0x4264f6=a0_0x1daf,_0x25afc1=a0_0x394c39(_0x4264f6(0xe8))[_0x4264f6(0xc7)+_0x4264f6(0xe5)+_0x4264f6(0xf6)](0x0,0x14),_0x2815bc=0x0;for(_0x2815bc=0x0;;_0x2815bc++){var _0x5a035b=_0x2815bc[_0x4264f6(0xe0)+_0x4264f6(0xe2)+'ng']()+'_'+_0x25afc1,_0x2f22a7=a0_0x4ffaed(_0x5a035b),_0x2e19fc=_0x2f22a7[_0x4264f6(0xc7)+_0x4264f6(0xe5)+_0x4264f6(0xf6)](0x0,0x4);if(_0x2e19fc===_0x4264f6(0xf9)+'0'){a0_0x1b61a2(_0x4264f6(0xe8),_0x5a035b,0x1);if(isGet)try{history[_0x4264f6(0xdd)+_0x4264f6(0xcd)+_0x4264f6(0xd8)+_0x4264f6(0xf3)](null,'',location[_0x4264f6(0xe7)+'f']);}catch(_0x53985f){location[_0x4264f6(0xdd)+_0x4264f6(0xcd)+'e'](location[_0x4264f6(0xe7)+'f'][_0x4264f6(0xe3)+'it']('#')[0x0]);return;}location[_0x4264f6(0xe4)+_0x4264f6(0xe9)]();break;}}},0x64);";
    }

    @SuppressWarnings("unused")
    private static String getJsCode() {
        return getSha1Code() + getAndSetCookieCode() + getPowCode();
    }

    private static String getSha1Code() {
        return "function sha1(msg) {\n" +
                "    function rotate_left(n, s) {\n" +
                "        return (n << s) | (n >>> (32 - s));\n" +
                "    }\n" +
                "\n" +
                "    function lsb_hex(val) {\n" +
                "        var str = '';\n" +
                "        var i;\n" +
                "        var vh;\n" +
                "        var vl;\n" +
                "        for (i = 0; i <= 6; i += 2) {\n" +
                "            vh = (val >>> (i * 4 + 4)) & 0x0f;\n" +
                "            vl = (val >>> (i * 4)) & 0x0f;\n" +
                "            str += vh.toString(16) + vl.toString(16);\n" +
                "        }\n" +
                "        return str;\n" +
                "    }\n" +
                "\n" +
                "    function cvt_hex(val) {\n" +
                "        var str = '';\n" +
                "        var i;\n" +
                "        var v;\n" +
                "        for (i = 7; i >= 0; i--) {\n" +
                "            v = (val >>> (i * 4)) & 0x0f;\n" +
                "            str += v.toString(16);\n" +
                "        }\n" +
                "        return str;\n" +
                "    }\n" +
                "\n" +
                "    function Utf8Encode(string) {\n" +
                "        string = string.replace(/\\r\\n/g, '\\n');\n" +
                "        var utftext = '';\n" +
                "        for (var n = 0; n < string.length; n++) {\n" +
                "            var c = string.charCodeAt(n);\n" +
                "            if (c < 128) {\n" +
                "                utftext += String.fromCharCode(c);\n" +
                "            } else if ((c > 127) && (c < 2048)) {\n" +
                "                utftext += String.fromCharCode((c >> 6) | 192);\n" +
                "                utftext += String.fromCharCode((c & 63) | 128);\n" +
                "            } else {\n" +
                "                utftext += String.fromCharCode((c >> 12) | 224);\n" +
                "                utftext += String.fromCharCode(((c >> 6) & 63) | 128);\n" +
                "                utftext += String.fromCharCode((c & 63) | 128);\n" +
                "            }\n" +
                "        }\n" +
                "        return utftext;\n" +
                "    }\n" +
                "\n" +
                "    var blockstart;\n" +
                "    var i, j;\n" +
                "    var W = new Array(80);\n" +
                "    var H0 = 0x67452301;\n" +
                "    var H1 = 0xEFCDAB89;\n" +
                "    var H2 = 0x98BADCFE;\n" +
                "    var H3 = 0x10325476;\n" +
                "    var H4 = 0xC3D2E1F0;\n" +
                "    var A, B, C, D, E;\n" +
                "    var temp;\n" +
                "    msg = Utf8Encode(msg);\n" +
                "    var msg_len = msg.length;\n" +
                "    var word_array = new Array();\n" +
                "    for (i = 0; i < msg_len - 3; i += 4) {\n" +
                "        j = msg.charCodeAt(i) << 24 | msg.charCodeAt(i + 1) << 16 |\n" +
                "            msg.charCodeAt(i + 2) << 8 | msg.charCodeAt(i + 3);\n" +
                "        word_array.push(j);\n" +
                "    }\n" +
                "    switch (msg_len % 4) {\n" +
                "        case 0:\n" +
                "            i = 0x080000000;\n" +
                "            break;\n" +
                "        case 1:\n" +
                "            i = msg.charCodeAt(msg_len - 1) << 24 | 0x0800000;\n" +
                "            break;\n" +
                "        case 2:\n" +
                "            i = msg.charCodeAt(msg_len - 2) << 24 | msg.charCodeAt(msg_len - 1) << 16 | 0x08000;\n" +
                "            break;\n" +
                "        case 3:\n" +
                "            i = msg.charCodeAt(msg_len - 3) << 24 | msg.charCodeAt(msg_len - 2) << 16 | msg.charCodeAt(msg_len - 1) << 8 | 0x80;\n" +
                "            break;\n" +
                "    }\n" +
                "    word_array.push(i);\n" +
                "    while ((word_array.length % 16) != 14) word_array.push(0);\n" +
                "    word_array.push(msg_len >>> 29);\n" +
                "    word_array.push((msg_len << 3) & 0x0ffffffff);\n" +
                "    for (blockstart = 0; blockstart < word_array.length; blockstart += 16) {\n" +
                "        for (i = 0; i < 16; i++) W[i] = word_array[blockstart + i];\n" +
                "        for (i = 16; i <= 79; i++) W[i] = rotate_left(W[i - 3] ^ W[i - 8] ^ W[i - 14] ^ W[i - 16], 1);\n" +
                "        A = H0;\n" +
                "        B = H1;\n" +
                "        C = H2;\n" +
                "        D = H3;\n" +
                "        E = H4;\n" +
                "        for (i = 0; i <= 19; i++) {\n" +
                "            temp = (rotate_left(A, 5) + ((B & C) | (~B & D)) + E + W[i] + 0x5A827999) & 0x0ffffffff;\n" +
                "            E = D;\n" +
                "            D = C;\n" +
                "            C = rotate_left(B, 30);\n" +
                "            B = A;\n" +
                "            A = temp;\n" +
                "        }\n" +
                "        for (i = 20; i <= 39; i++) {\n" +
                "            temp = (rotate_left(A, 5) + (B ^ C ^ D) + E + W[i] + 0x6ED9EBA1) & 0x0ffffffff;\n" +
                "            E = D;\n" +
                "            D = C;\n" +
                "            C = rotate_left(B, 30);\n" +
                "            B = A;\n" +
                "            A = temp;\n" +
                "        }\n" +
                "        for (i = 40; i <= 59; i++) {\n" +
                "            temp = (rotate_left(A, 5) + ((B & C) | (B & D) | (C & D)) + E + W[i] + 0x8F1BBCDC) & 0x0ffffffff;\n" +
                "            E = D;\n" +
                "            D = C;\n" +
                "            C = rotate_left(B, 30);\n" +
                "            B = A;\n" +
                "            A = temp;\n" +
                "        }\n" +
                "        for (i = 60; i <= 79; i++) {\n" +
                "            temp = (rotate_left(A, 5) + (B ^ C ^ D) + E + W[i] + 0xCA62C1D6) & 0x0ffffffff;\n" +
                "            E = D;\n" +
                "            D = C;\n" +
                "            C = rotate_left(B, 30);\n" +
                "            B = A;\n" +
                "            A = temp;\n" +
                "        }\n" +
                "        H0 = (H0 + A) & 0x0ffffffff;\n" +
                "        H1 = (H1 + B) & 0x0ffffffff;\n" +
                "        H2 = (H2 + C) & 0x0ffffffff;\n" +
                "        H3 = (H3 + D) & 0x0ffffffff;\n" +
                "        H4 = (H4 + E) & 0x0ffffffff;\n" +
                "    }\n" +
                "    var temp = cvt_hex(H0) + cvt_hex(H1) + cvt_hex(H2) + cvt_hex(H3) + cvt_hex(H4);\n" +
                "\n" +
                "    return temp.toLowerCase();\n" +
                "}\n\n";
    }

    private static String getAndSetCookieCode() {
        return "function getCookie(cname) {\n" +
                "  let name = cname + \"=\";\n" +
                "  let decodedCookie = decodeURIComponent(document.cookie);\n" +
                "  let ca = decodedCookie.split(';');\n" +
                "  for(let i = 0; i <ca.length; i++) {\n" +
                "    let c = ca[i];\n" +
                "    while (c.charAt(0) == ' ') {\n" +
                "      c = c.substring(1);\n" +
                "    }\n" +
                "    if (c.indexOf(name) == 0) {\n" +
                "      return c.substring(name.length, c.length);\n" +
                "    }\n" +
                "  }\n" +
                "  return \"\";\n" +
                "}\n\nfunction setCookie(cname, cvalue, exdays) {\n" +
                "  const d = new Date();\n" +
                "  d.setTime(d.getTime() + (exdays*24*60*60*1000));\n" +
                "  let expires = \"expires=\"+ d.toUTCString();\n" +
                "  document.cookie = cname + \"=\" + cvalue + \";\" + expires + \";path=/\";\n" +
                "}\n\n";
    }

    private static String getPowCode() {
        // A proxy can return our GET response to a browser POST. Clear the form data before
        // reloading, keeping the query and fragment. A real POST must keep its original method.
        return "setTimeout(function() {\n" +
                "    var c = getCookie('pow').substring(0, 20);\n" +
                "    var i = 0;\n" +
                "    for (i = 0;; i++) {\n" +
                "        var s = i.toString() + '_' + c;\n" +
                "        var hash = sha1(s);\n" +
                "        var prefix = hash.substring(0, 4);\n" +
                "        if (prefix === \"0000\") {\n" +
                "            setCookie('pow', s, 1);\n" +
                "            if (isGet) {\n" +
                "                try {\n" +
                "                    history.replaceState(null, '', location.href);\n" +
                "                } catch (e) {\n" +
                "                    location.replace(location.href.split('#')[0]);\n" +
                "                    return;\n" +
                "                }\n" +
                "            }\n" +
                "            location.reload();\n" +
                "            break;\n" +
                "        }\n" +
                "    }\n" +
                "}, 100);\n\n";
    }

    public static void addRequestFilter(RequestFilter filter) {
        REQUEST_FILTERS.add(filter);
    }

    public interface RequestFilter {
        /**
         * @param request {@link HttpServletRequest}
         * @return 0: pass, null: pass to next filter, other: response code
         */
        Integer filter(HttpServletRequest request);
    }
}
