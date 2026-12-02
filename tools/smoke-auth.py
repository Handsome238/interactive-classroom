"""Compose 双实例会话冒烟测试；不输出 Cookie 或密码。只用于本机测试入口。"""
import http.client
import json
from http.cookies import SimpleCookie
from pathlib import Path

root = Path(__file__).resolve().parent.parent
env = dict(line.split('=', 1) for line in (root / '.env').read_text(encoding='utf-8').splitlines()
           if line.strip() and not line.startswith('#') and '=' in line)


def request(port, method, path, cookie=None, csrf=None, body=None):
    headers = {'Origin': env['APP_ALLOWED_ORIGINS'].split(',')[0], 'Accept': 'application/json'}
    if cookie:
        headers['Cookie'] = cookie
    if csrf:
        headers['X-CSRF-Token'] = csrf
    payload = None if body is None else json.dumps(body)
    if payload:
        headers['Content-Type'] = 'application/json'
    conn = http.client.HTTPConnection('127.0.0.1', port, timeout=10)
    try:
        conn.request(method, '/api/v1' + path, body=payload, headers=headers)
        response = conn.getresponse()
        result = json.loads(response.read())
        cookies = SimpleCookie()
        for key, value in response.getheaders():
            if key.lower() == 'set-cookie':
                cookies.load(value)
        sid = 'SID=' + cookies['SID'].value if 'SID' in cookies else cookie
        return response.status, result, sid
    finally:
        conn.close()


status, pre, cookie = request(18080, 'GET', '/auth/csrf')
assert status == 200, f'CSRF failed: HTTP {status}'
status, session, cookie = request(18082, 'POST', '/auth/login', cookie, pre['data']['csrfToken'],
                                {'username': 'teacher01', 'password': env['SEED_TEACHER_PASSWORD']})
assert status == 200, f'Cross-instance login failed: HTTP {status}'
assert session['data']['user']['role'] == 'TEACHER'
for port in [18080, 18082]:
    status, me, _ = request(port, 'GET', '/auth/me', cookie)
    assert status == 200 and me['data']['userId'] == session['data']['user']['userId'], 'Shared session failed'
status, _, _ = request(18080, 'POST', '/auth/logout', cookie, session['data']['csrfToken'])
assert status == 200, 'Logout failed'
status, error, _ = request(18082, 'GET', '/auth/me', cookie)
assert status == 401 and error['code'] == 'AUTH_REQUIRED', 'Revocation failed'
print('PASS: A CSRF → B login → A/B identity → A logout → B revoked')
