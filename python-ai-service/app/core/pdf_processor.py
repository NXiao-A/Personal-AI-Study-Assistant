from pypdf import PdfReader
import io

class PDFProcessor:
    """
    PDF 解析工具类
    负责从上传的字节流中提取文本
    """
    
    @staticmethod
    def extract_text(file_bytes: bytes) -> str:
        """
        从 PDF 字节流中提取所有文本
        """
        pdf_file = io.BytesIO(file_bytes)
        reader = PdfReader(pdf_file)
        text = ""
        for page in reader.pages:
            page_text = page.extract_text()
            if page_text:
                text += page_text + "\n"
        return text

pdf_processor = PDFProcessor()
