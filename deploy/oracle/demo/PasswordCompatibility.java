import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;

/** 실제 애플리케이션과 같은 Spring encoder로 검사. 비밀번호/해시는 출력하지 않는다. */
class PasswordCompatibility {
  public static void main(String[] args) {
    String password = System.getenv("DEMO_CHECK_PASSWORD");
    String hash = System.getenv("DEMO_CHECK_HASH");
    BCryptPasswordEncoder encoder = new BCryptPasswordEncoder();
    if (password == null || hash == null || !encoder.matches(password, hash)
        || encoder.matches(password + "invalid", hash)) {
      System.exit(1);
    }
    System.out.println("SPRING_BCRYPT_OK");
  }
}
