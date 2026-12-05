"""A 模块双实例 HTTP 验收；使用本机调试端口，账号密码从本地环境文件读取。"""
import argparse
import http.client
import json
from http.cookies import SimpleCookie
from pathlib import Path
from uuid import uuid4


class Client:
    def __init__(self, origin):
        self.origin = origin
        self.cookie = None
        self.csrf = None
        self.last_headers = {}
        self.join_attempts = 0

    def request(self, port, method, path, body=None, key=None, expected=200):
        headers = {'Origin': self.origin, 'Accept': 'application/json'}
        if self.cookie:
            headers['Cookie'] = self.cookie
        if method != 'GET' and self.csrf:
            headers['X-CSRF-Token'] = self.csrf
        if key:
            headers['Idempotency-Key'] = str(key)
        payload = None
        if body is not None:
            headers['Content-Type'] = 'application/json'
            payload = json.dumps(body).encode('utf-8')
        connection = http.client.HTTPConnection('127.0.0.1', port, timeout=15)
        try:
            if method == 'POST' and path == '/memberships':
                self.join_attempts += 1
            connection.request(method, '/api/v1' + path, body=payload, headers=headers)
            response = connection.getresponse()
            content = json.loads(response.read())
            self.last_headers = {name.lower(): value for name, value in response.getheaders()}
            cookies = SimpleCookie()
            for name, value in response.getheaders():
                if name.lower() == 'set-cookie':
                    cookies.load(value)
            if 'SID' in cookies:
                self.cookie = 'SID=' + cookies['SID'].value if cookies['SID'].value else None
            assert response.status == expected, f'{method} {path}: HTTP {response.status}, code={content.get("code")}'
            if expected < 300:
                assert content['code'] == 'OK' and content['requestId'] and content['serverTime']
                return content['data']
            return content
        finally:
            connection.close()

    def login(self, first, second, username, password):
        self.csrf = self.request(first, 'GET', '/auth/csrf')['csrfToken']
        session = self.request(second, 'POST', '/auth/login', {'username': username, 'password': password})
        self.csrf = session['csrfToken']
        return session['user']


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--port-a', type=int, default=18080)
    parser.add_argument('--port-b', type=int, default=18082)
    parser.add_argument('--env-file', type=Path, default=Path(__file__).resolve().parent.parent / '.env')
    args = parser.parse_args()
    env = dict(line.split('=', 1) for line in args.env_file.read_text(encoding='utf-8-sig').splitlines()
               if line.strip() and not line.startswith('#') and '=' in line)
    origin = env['APP_ALLOWED_ORIGINS'].split(',')[0]
    a, b = args.port_a, args.port_b
    teacher, student = Client(origin), Client(origin)
    assert teacher.login(a, b, 'teacher01', env['SEED_TEACHER_PASSWORD'])['role'] == 'TEACHER'
    user = student.login(b, a, 'student01', env['SEED_STUDENT_PASSWORD'])
    assert user['role'] == 'STUDENT'

    create_key, join_key = uuid4(), uuid4()
    room_input = {'title': '双实例课堂验收', 'capacity': 1}
    room = teacher.request(a, 'POST', '/rooms', room_input, create_key, expected=201)
    assert teacher.request(b, 'POST', '/rooms', room_input, create_key) == room
    assert teacher.last_headers.get('x-idempotent-replay') == 'true'
    room_path = '/rooms/' + room['roomId']
    join_input = {'joinCode': room['joinCode']}
    membership = student.request(b, 'POST', '/memberships', join_input, join_key)
    assert membership['room']['joinCode'] is None
    assert student.request(a, 'POST', '/memberships', join_input, join_key) == membership
    assert len(teacher.request(a, 'GET', room_path + '/members')['items']) == 1
    assert any(item['roomId'] == room['roomId'] for item in student.request(b, 'GET', '/rooms')['items'])
    assert student.request(a, 'GET', room_path)['joinCode'] is None

    teacher.request(b, 'PATCH', room_path, {'expectedVersion': 1, 'title': '跨实例同步后的课堂', 'capacity': 1}, uuid4())
    assert teacher.request(a, 'GET', room_path)['version'] == 2
    teacher.request(a, 'POST', room_path + '/start', {'expectedVersion': 2}, uuid4())
    running = student.request(b, 'GET', room_path + '/snapshot')
    assert running['room']['state'] == 'RUNNING' and running['throughSeq'] == '3'
    assert running['room']['joinCode'] is None and running['statistics'] is None

    student.request(a, 'POST', room_path + '/leave', key=uuid4())
    assert teacher.request(b, 'GET', room_path + '/members')['items'][0]['membershipState'] == 'LEFT'
    student.request(b, 'GET', room_path + '/snapshot', expected=403)
    rejoined = student.request(b, 'POST', '/memberships', join_input, uuid4())
    assert rejoined['member']['joinedAt'] == membership['member']['joinedAt']
    teacher.request(a, 'POST', room_path + '/members/' + user['userId'] + '/kick', {'reason': '验收权限撤销'}, uuid4())
    assert student.request(b, 'POST', '/memberships', join_input, join_key, expected=403)['code'] == 'MEMBER_KICKED'
    student.request(b, 'GET', room_path, expected=403)

    end_key = uuid4()
    ended = teacher.request(b, 'POST', room_path + '/end', {'expectedVersion': 3}, end_key)
    assert ended['state'] == 'ENDED' and ended['version'] == 4
    assert teacher.request(a, 'POST', room_path + '/end', {'expectedVersion': 3}, end_key) == ended
    snapshot = teacher.request(a, 'GET', room_path + '/snapshot')
    assert snapshot['throughSeq'] == '7' and snapshot['room']['state'] == 'ENDED'

    # 已移出的账号继续提交合法格式的加入尝试，同样计入配额；两个节点共享每账号 10 次额度。
    assert student.join_attempts < 10
    for attempt in range(10 - student.join_attempts):
        denied = student.request(a if attempt % 2 == 0 else b, 'POST', '/memberships', join_input, uuid4(), expected=403)
        assert denied['code'] == 'MEMBER_KICKED'
    limited = student.request(b, 'POST', '/memberships', join_input, uuid4(), expected=429)
    assert limited['code'] == 'RATE_LIMITED'
    assert 1 <= int(student.last_headers['retry-after']) <= 60

    for client in (teacher, student):
        client.request(a, 'POST', '/auth/logout')
        client.request(b, 'GET', '/auth/me', expected=401)
    print('PASS: cross-instance create/replay, join, query, update, start, snapshot, leave/rejoin, kick/revoke, end/replay, shared join quota, logout')


if __name__ == '__main__':
    main()
