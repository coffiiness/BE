"""운영 Compose의 신뢰 프록시 전달 계약 검증. 실행: python -m unittest tools/deployment/test_trusted_proxies_compose.py"""
import os
import re
import unittest
from pathlib import Path

ROOT = Path(os.environ.get('CALFIT_BE_ROOT', Path(__file__).resolve().parents[2]))


def core_api_environment(text):
    service = re.search(r'\n  core-api:\n(.*?)(?=\n  [a-z][\w-]*:\n|\nnetworks:)', text, re.S)
    assert service, 'core-api 서비스 없음'
    env = re.search(r'\n    environment:\n(.*?)(?=\n    [a-z_]+:)', service.group(1), re.S)
    assert env, 'core-api environment 없음'
    return env.group(1)


class TrustedProxiesComposeTest(unittest.TestCase):
    def setUp(self):
        self.compose = (ROOT / 'docker-compose.prod.yml').read_text(encoding='utf-8').replace('\r\n', '\n')
        self.example = (ROOT / '.env.prod.example').read_text(encoding='utf-8').replace('\r\n', '\n')

    def test_operator_variable_is_mapped_to_spring_binding_name_with_empty_default(self):
        env = core_api_environment(self.compose)
        self.assertRegex(env, r'(?m)^      APP_ABUSE_TRUSTEDPROXIES: \$\{APP_ABUSE_TRUSTED_PROXIES:-\}$')
        # 표준 이름 한 곳만 전달(밑줄 표기 동시 전달 시 값 충돌 혼선 방지)
        self.assertNotRegex(env, r'(?m)^      APP_ABUSE_TRUSTED_PROXIES:')

    def test_no_broad_or_hardcoded_trust_in_compose_or_example(self):
        for text in (core_api_environment(self.compose), self.example):
            for broad in ('0.0.0.0/0', '::/0', '10.0.0.0/8', '172.16.0.0/12', '192.168.0.0/16'):
                self.assertNotIn(broad + '\n', text.replace(',', '\n') + '\n')
        self.assertRegex(self.example, r'(?m)^APP_ABUSE_TRUSTED_PROXIES=$')

    def test_forwarding_strategy_remains_framework_not_native(self):
        env = core_api_environment(self.compose)
        self.assertRegex(env, r'(?m)^      SERVER_FORWARDHEADERSSTRATEGY: framework$')


if __name__ == '__main__':
    unittest.main()
